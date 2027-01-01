#!/usr/bin/env python3
"""把 EAVPlayer Android APK 发布到更新服务（R2 直传 + 幂等分发）。

版本信息取自 app/build.gradle.kts 的 versionName / versionCode；
发布 Token 只从环境变量 PUBLISH_TOKEN 或被 git 忽略的 local.properties 的
app.updatePublishToken 读取，不会写入仓库或输出到日志。
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import subprocess
import sys
import tempfile
import time
import uuid
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DEFAULT_BASE_URL = "https://zp.ntutn.top"
DEFAULT_SOFTWARE = "eavplayer"
DEFAULT_APK = ROOT / "app" / "build" / "outputs" / "apk" / "release" / "app-release.apk"
ANDROID_TARGETS = [
    {"os": "Android", "arch": "ARM64"},
    {"os": "Android", "arch": "X86_64"},
]


def parse_properties(path: Path) -> dict[str, str]:
    props: dict[str, str] = {}
    if not path.is_file():
        return props
    for raw_line in path.read_text(encoding="utf-8").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#") or line.startswith("!"):
            continue
        sep = -1
        for idx, ch in enumerate(line):
            if ch in ("=", ":"):
                sep = idx
                break
        if sep <= 0:
            continue
        props[line[:sep].strip()] = line[sep + 1:].strip()
    return props


def read_app_version() -> tuple[str, str]:
    """从 app/build.gradle.kts 读取 versionName / versionCode。"""
    text = (ROOT / "app" / "build.gradle.kts").read_text(encoding="utf-8")
    code_match = re.search(r"versionCode\s*=\s*([0-9]+)", text)
    name_match = re.search(r'versionName\s*=\s*"([^"]+)"', text)
    if not code_match or not name_match:
        raise RuntimeError("无法从 app/build.gradle.kts 读取 versionCode / versionName")
    return name_match.group(1), code_match.group(1)


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def markdown_to_plain(markdown: str) -> str:
    text = re.sub(r"(?m)^#{1,6}\s*", "", markdown)
    text = re.sub(r"`([^`]*)`", r"\1", text)
    text = re.sub(r"\[([^\]]+)\]\([^)]+\)", r"\1", text)
    return text.replace("**", "").replace("__", "").strip()


def extract_version_notes(markdown: str, version_name: str) -> str:
    """若 notes 文件是按版本分节的 CHANGELOG，则只取当前版本那一节。"""
    heading = re.compile(rf"(?m)^##\s+\[?{re.escape(version_name)}\]?\b.*$")
    match = heading.search(markdown)
    if not match:
        return markdown
    rest = markdown[match.end():]
    next_heading = re.search(r"(?m)^##\s+", rest)
    section = rest[:next_heading.start()] if next_heading else rest
    return section.strip()


def curl_quote(value: str) -> str:
    escaped = value.replace("\\", "\\\\").replace('"', '\\"').replace("\n", "\\n")
    return f'"{escaped}"'


def run_curl(
    *,
    method: str,
    url: str,
    headers: dict[str, str],
    data_file: Path | None = None,
    upload_file: Path | None = None,
    timeout_seconds: int = 300,
) -> tuple[int, dict[str, str], bytes]:
    with tempfile.NamedTemporaryFile(delete=False) as hdr_tmp, tempfile.NamedTemporaryFile(delete=False) as body_tmp:
        hdr_path = Path(hdr_tmp.name)
        body_path = Path(body_tmp.name)

    try:
        config_lines = [
            f"request = {curl_quote(method)}",
            f"url = {curl_quote(url)}",
            f"dump-header = {curl_quote(str(hdr_path))}",
            f"output = {curl_quote(str(body_path))}",
            f"max-time = {timeout_seconds}",
            "silent",
            "show-error",
        ]
        for k, v in headers.items():
            config_lines.append(f"header = {curl_quote(f'{k}: {v}')}")
        if data_file is not None:
            config_lines.append(f"data-binary = {curl_quote('@' + str(data_file))}")
        if upload_file is not None:
            config_lines.append(f"upload-file = {curl_quote(str(upload_file))}")

        proc = subprocess.run(
            ["curl", "--config", "-"],
            input=("\n".join(config_lines) + "\n").encode("utf-8"),
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            check=False,
        )
        if proc.returncode != 0:
            err = proc.stderr.decode("utf-8", errors="replace").strip()
            raise RuntimeError(f"curl failed (exit {proc.returncode}): {err}")

        raw_headers = hdr_path.read_text(encoding="iso-8859-1", errors="replace")
        status_code = 0
        resp_headers: dict[str, str] = {}
        for line in raw_headers.splitlines():
            if line.startswith("HTTP/"):
                parts = line.split()
                if len(parts) >= 2 and parts[1].isdigit():
                    status_code = int(parts[1])
                    resp_headers = {}
            elif ":" in line:
                k, v = line.split(":", 1)
                resp_headers[k.strip().lower()] = v.strip()

        return status_code, resp_headers, body_path.read_bytes()
    finally:
        hdr_path.unlink(missing_ok=True)
        body_path.unlink(missing_ok=True)


def load_or_create_key(path: Path) -> str:
    if path.is_file():
        existing = path.read_text(encoding="utf-8").strip()
        if existing:
            return existing
    key = str(uuid.uuid4())
    with path.open("x", encoding="utf-8") as stream:
        stream.write(key)
    return key


def parse_retry_after(headers: dict[str, str], default_seconds: int = 2) -> int:
    val = headers.get("retry-after", "").strip()
    if val.isdigit():
        return max(1, min(int(val), 60))
    return default_seconds


def decode_json(body: bytes) -> dict:
    return json.loads(body.decode("utf-8"))


def error_code_from_body(body: bytes) -> str | None:
    try:
        data = decode_json(body)
    except Exception:
        return None
    err = data.get("error")
    if isinstance(err, dict) and isinstance(err.get("code"), str):
        return err["code"]
    return None


def main() -> int:
    parser = argparse.ArgumentParser(description="Upload and publish an EAVPlayer APK via R2 to the update service.")
    parser.add_argument("--file", default=str(DEFAULT_APK), help="Path to the APK (default: app-release.apk)")
    parser.add_argument("--filename", help="Filename registered in R2 (default: eavplayer-<versionName>.apk)")
    parser.add_argument("--title", help="Distribution title (default: 'EAVPlayer <versionName>')")
    parser.add_argument("--package-name", help="Package display name (default: 'EAVPlayer <versionName> Android 通用 APK')")
    parser.add_argument("--notes-file", help="Markdown release notes shown in the update dialog")
    parser.add_argument("--version-name", help="Override versionName from app/build.gradle.kts")
    parser.add_argument("--version-code", help="Override versionCode from app/build.gradle.kts")
    parser.add_argument("--base-url", help="Override update service base URL")
    parser.add_argument("--software", help="Override software internal name")
    parser.add_argument("--state-dir", help="Directory for persisted idempotency keys and receipts")
    parser.add_argument("--dry-run", action="store_true", help="Validate inputs and print the release plan without network access")
    args = parser.parse_args()

    local_props = parse_properties(ROOT / "local.properties")
    base_url = (args.base_url or DEFAULT_BASE_URL).rstrip("/")
    software = (args.software or DEFAULT_SOFTWARE).strip()
    detected_name, detected_code = read_app_version()
    version_name = (args.version_name or detected_name).strip()
    version_code = (args.version_code or detected_code).strip()
    token = (os.environ.get("PUBLISH_TOKEN") or local_props.get("app.updatePublishToken") or "").strip()

    if not version_name or not re.fullmatch(r"[1-9][0-9]{0,18}", version_code):
        print("Error: invalid versionName or versionCode.", file=sys.stderr)
        return 2
    if not re.fullmatch(r"[a-z0-9][a-z0-9._-]{0,99}", software):
        print(f"Error: invalid software internal name: {software!r}", file=sys.stderr)
        return 2

    apk_path = Path(args.file).resolve()
    if not apk_path.is_file():
        print(f"Error: APK not found: {apk_path}", file=sys.stderr)
        return 2
    filename = (args.filename or f"eavplayer-{version_name}.apk").strip()
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]{0,127}", filename):
        print(f"Error: invalid filename: {filename!r}", file=sys.stderr)
        return 2

    notes_md = ""
    if args.notes_file:
        notes_path = Path(args.notes_file).resolve()
        if not notes_path.is_file():
            print(f"Error: notes file not found: {notes_path}", file=sys.stderr)
            return 2
        notes_md = notes_path.read_text(encoding="utf-8").strip()
        notes_md = re.sub(r"\A#\s+Changelog\s*\n+", "", notes_md, flags=re.IGNORECASE).strip()
        notes_md = extract_version_notes(notes_md, version_name)
    notes_text = markdown_to_plain(notes_md)

    title = (args.title or f"EAVPlayer {version_name}").strip()
    package_name = (args.package_name or f"EAVPlayer {version_name} Android 通用 APK").strip()
    file_size = apk_path.stat().st_size
    file_sha256 = sha256_file(apk_path)

    print(f"Release: software={software}, baseUrl={base_url}, version={version_name} ({version_code})")
    print(f"Targets: Android ARM64 / X86_64 apk, title={title!r}, packageName={package_name!r}")
    print(f"Package: {filename} (from {apk_path.name}), size={file_size} bytes, sha256={file_sha256}")
    print(f"Notes: markdown={len(notes_md)} chars, plain={len(notes_text)} chars")

    if args.dry_run:
        print("DRY RUN: no network requests were sent.")
        return 0

    if not token or re.search(r"\s", token):
        print("Error: missing publish token (set PUBLISH_TOKEN or app.updatePublishToken in local.properties).", file=sys.stderr)
        return 2
    if not base_url.startswith("https://"):
        print("Error: base URL must use https:// for production publishing.", file=sys.stderr)
        return 2

    state_dir = Path(args.state_dir) if args.state_dir else (ROOT / "build" / "publish" / f"{version_name}-{version_code}")
    state_dir.mkdir(parents=True, exist_ok=True)

    # 1. 登记 R2 上传（幂等；重试沿用同一幂等键与同一请求字节）
    upload_req_path = state_dir / "upload-request.json"
    upload_key_path = state_dir / "upload.key"
    upload_grant_path = state_dir / "upload-grant.json"

    if not upload_req_path.is_file():
        upload_payload = {
            "filename": filename,
            "size": str(file_size),
            "checksumAlgorithm": "sha256",
            "checksumValue": file_sha256,
        }
        upload_req_path.write_text(json.dumps(upload_payload, ensure_ascii=False), encoding="utf-8")
    upload_key = load_or_create_key(upload_key_path)

    if upload_grant_path.is_file():
        grant = json.loads(upload_grant_path.read_text(encoding="utf-8"))
        print(f"Reusing existing upload grant: uploadId={grant['uploadId']}")
    else:
        status, _, body = run_curl(
            method="POST",
            url=f"{base_url}/api/v1/publish/{software}/uploads",
            headers={
                "Authorization": f"Bearer {token}",
                "Content-Type": "application/json",
                "Idempotency-Key": upload_key,
            },
            data_file=upload_req_path,
            timeout_seconds=60,
        )
        if status not in (200, 201):
            if status == 403:
                print("提示：发布 Token 可能缺少 R2 权限，或服务未启用 R2；请到管理后台检查 Token 权限。", file=sys.stderr)
            print(f"Error: upload registration failed (HTTP {status}): {body.decode('utf-8', errors='replace')}", file=sys.stderr)
            return 1
        grant = decode_json(body)
        upload_grant_path.write_text(json.dumps(grant, ensure_ascii=False, indent=2), encoding="utf-8")
        os.chmod(upload_grant_path, 0o600)
        print(f"Upload registered (HTTP {status}): uploadId={grant['uploadId']}, status={grant.get('status')}")

    upload_id = grant["uploadId"]

    # 查询当前状态，支持中断后续传
    status, _, body = run_curl(
        method="GET",
        url=f"{base_url}/api/v1/publish/{software}/uploads/{upload_id}",
        headers={"Authorization": f"Bearer {token}"},
        timeout_seconds=60,
    )
    if status != 200:
        print(f"Error: failed to query upload status (HTTP {status}): {body.decode('utf-8', errors='replace')}", file=sys.stderr)
        return 1
    upload_status = decode_json(body).get("status")
    print(f"Current upload status: {upload_status}")

    # 2. 直传预签名地址（绝不携带 Authorization，不跟随重定向）
    if upload_status == "ISSUED":
        upload_url = grant["uploadUrl"]
        upload_method = grant.get("method", "PUT")
        upload_headers = {
            k: v for k, v in (grant.get("headers") or {}).items() if k.lower() != "authorization"
        }
        print(f"Uploading {file_size} bytes directly to R2...")
        put_status, _, put_body = run_curl(
            method=upload_method,
            url=upload_url,
            headers=upload_headers,
            upload_file=apk_path,
            timeout_seconds=600,
        )
        if not (200 <= put_status < 300):
            print(f"Error: direct R2 upload failed (HTTP {put_status}): {put_body.decode('utf-8', errors='replace')}", file=sys.stderr)
            return 1
        print(f"Direct R2 upload succeeded (HTTP {put_status}).")

    # 3. 完成校验：只有 READY 才能用于发布；202 时按 Retry-After 轮询
    if upload_status not in ("READY", "ATTACHED"):
        empty_json_path = state_dir / "empty.json"
        empty_json_path.write_text("{}", encoding="utf-8")

        comp_status, comp_headers, comp_body = run_curl(
            method="POST",
            url=f"{base_url}/api/v1/publish/{software}/uploads/{upload_id}/complete",
            headers={
                "Authorization": f"Bearer {token}",
                "Content-Type": "application/json",
            },
            data_file=empty_json_path,
            timeout_seconds=120,
        )
        if comp_status not in (200, 202):
            print(f"Error: upload complete failed (HTTP {comp_status}): {comp_body.decode('utf-8', errors='replace')}", file=sys.stderr)
            return 1

        comp_data = decode_json(comp_body)
        upload_status = comp_data.get("status")
        print(f"Complete response (HTTP {comp_status}): status={upload_status}")

        polls = 0
        while upload_status == "VERIFYING" and polls < 30:
            time.sleep(parse_retry_after(comp_headers, default_seconds=2))
            polls += 1
            poll_status, comp_headers, poll_body = run_curl(
                method="GET",
                url=f"{base_url}/api/v1/publish/{software}/uploads/{upload_id}",
                headers={"Authorization": f"Bearer {token}"},
                timeout_seconds=60,
            )
            if poll_status != 200:
                print(f"Error: upload poll failed (HTTP {poll_status}): {poll_body.decode('utf-8', errors='replace')}", file=sys.stderr)
                return 1
            comp_data = decode_json(poll_body)
            upload_status = comp_data.get("status")
            print(f"Poll #{polls}: status={upload_status}")

        if upload_status != "READY":
            print(f"Error: upload is not READY (status={upload_status}): {json.dumps(comp_data, ensure_ascii=False)}", file=sys.stderr)
            return 1
        print(f"Upload verified READY: size={comp_data.get('size')}")

    # 4. 创建分发（幂等；重试沿用同一幂等键与原请求文件）
    release_req_path = state_dir / "release-request.json"
    release_key_path = state_dir / "release.key"
    release_receipt_path = state_dir / "release-receipt.json"
    package_payload = {
        "name": package_name,
        "packageType": "apk",
        "versionCode": version_code,
        "versionName": version_name,
        "targets": ANDROID_TARGETS,
        "source": "r2",
        "uploadId": upload_id,
    }

    if not release_req_path.is_file():
        release_payload: dict = {"title": title, "packages": [package_payload]}
        if notes_md:
            release_payload["descriptionMarkdown"] = notes_md
        if notes_text:
            release_payload["descriptionPlainText"] = notes_text
        release_req_path.write_text(json.dumps(release_payload, ensure_ascii=False), encoding="utf-8")
    release_key = load_or_create_key(release_key_path)

    dist_status, _, dist_body = run_curl(
        method="POST",
        url=f"{base_url}/api/v1/publish/{software}/distributions",
        headers={
            "Authorization": f"Bearer {token}",
            "Content-Type": "application/json",
            "Idempotency-Key": release_key,
        },
        data_file=release_req_path,
        timeout_seconds=60,
    )
    if dist_status not in (200, 201):
        code = error_code_from_body(dist_body)
        print(
            f"Error: distribution publish failed (HTTP {dist_status}, code={code}): "
            f"{dist_body.decode('utf-8', errors='replace')}",
            file=sys.stderr,
        )
        return 1

    receipt = decode_json(dist_body)
    release_receipt_path.write_text(json.dumps(receipt, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"Distribution published successfully (HTTP {dist_status})!")
    print(json.dumps(receipt, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
