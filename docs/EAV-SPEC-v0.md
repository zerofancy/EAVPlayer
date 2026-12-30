# EAV-SPEC-v0 — 私有加密媒体容器与密钥分发协议

状态：**v0 草案**（对应里程碑 M0/M1） · 项目：EAVPlayer
参考实现：`eav-core`（JVM/Android 共用）、`server`（Ktor）、`app`（Android）

---

## 0. 设计目标与威胁模型

EAV（Encrypted A/V）是一个单用户私有云媒体方案，覆盖视频、音频、图片三类内容，支持：

1. **流式播放**：边下边解边播，按 chunk 粒度做 HTTP Range 拖动；
2. **缓存回放**：密文落地本地缓存文件，离线可播；
3. **混合加密**：对称加密保护内容，非对称（HPKE/X25519）保护对称密钥的分发。

威胁模型（自用场景，L1~L2）：

| 防护 | 手段 |
|---|---|
| 文件被拷走 / 中途截获 | AES-256-GCM 全程加密，无 key 不可读 |
| 密钥被网络嗅探 | HPKE 封装下发，只有设备私钥能解 |
| 密文被篡改 / 移花接木 | GCM 认证标签 + AAD 绑定 fileUuid/chunkIndex + 头部 HMAC |
| 服务端数据库泄露（静态） | content key 用服务端 master key 再包一层 |
| 私钥被应用沙箱导出 | Android Keystore AES 密钥信封加密落盘（M4：TEE 内 X25519） |

**不防护**（已知边界）：已解锁设备上的录屏、root 后的内存 dump、反编译客户端获取解密逻辑。
密钥一旦进入客户端参与播放，逻辑上无法对抗拿到运行时内存的攻击者；本方案的目标是把成本提高到"值得逆向"以上。

---

## 1. 密钥体系

```
客户端设备密钥对（X25519）
  skR：Android Keystore AES 密钥信封加密后存于应用私有目录（M4: TEE 内生成，永不落软件内存）
  pkR：注册到服务端（绑定登录态，防公钥替换攻击）
        │
        ▼  播放时：HPKE Base 模式封装下发
content key Kc（每文件 32B 随机）
  ├─ AES-256-GCM 加密所有 chunk
  ├─ HKDF 派生头部 MAC 密钥 Kh
  ├─ HKDF 派生内嵌封面密钥 K_cover（M4）
  ├─ HKDF 派生进度预览包密钥 K_preview（M4）
  └─ 静态存储：AES-256-GCM(masterKey, Kc)，master.key 在服务端 data 目录
```

### 1.1 HPKE 套件（RFC 9180，Base 模式）

| 参数 | 值 |
|---|---|
| KEM | DHKEM(X25519, HKDF-SHA256)，`kem_id = 0x0020` |
| KDF | HKDF-SHA256，`kdf_id = 0x0001` |
| AEAD | AES-256-GCM，`aead_id = 0x0002`，Nk=32, Nn=12, Nt=16 |
| mode | `mode_base = 0x00` |
| info | `"EAV-v0" \|\| fileUuid(16)`（ASCII 前缀 + 容器内随机 UUID） |
| aad | 与 info 相同（信封绑定文件身份） |
| 信封格式 | `enc(32) \|\| ct(48)` = **80 字节**，ct = AES-GCM(K, nonce, aad, Kc) |

实现要点：
- X25519 使用 BouncyCastle 轻量级 API，保证 JVM/Android 行为一致；
- nonce = `base_nonce XOR I2OSP(0, 12)`（单次封装，seq=0）；
- 客户端 Decap 参数化：`openEnvelope(..., decap = ...)`，M4 通过 `Hpke.decapFromDh` 把 X25519 DH 放进 Android Keystore TEE；
- 验证：RFC 9180 Appendix A.1 官方测试向量（`HpkeRfc9180Test`）。

### 1.2 头部 MAC 密钥派生

```
Kh = HKDF-Expand(prk = Kc, info = "eav-header-mac" || fileUuid, L = 32)
MAC = HMAC-SHA256(Kh, headerBytes[0, headerSize - 32])
```

作用：头与 chunk 表是明文的（流式需要先读），MAC 防止攻击者篡改 chunk 表
（例如把 offset 指向别处、篡改时长/轨道信息）。Kc 到位后客户端才能验 MAC。

---

## 2. 容器二进制布局

所有整数**大端**。文件 = `[明文头][密文 chunk …]`，无其他区域。

```
┌────────────────────────────────────────────────────────┐
│ 固定前缀（48 字节）                                       │
│ 0   4  magic "EAV1"                                     │
│ 4   1  version = 0                                      │
│ 5   1  flags  bit0=HAS_VIDEO bit1=HAS_AUDIO bit2=BLOB bit3=HAS_COVER │
│ 6   2  reserved = 0                                     │
│ 8   16 fileUuid（随机 16B，= 服务端文件 id 的原始字节）      │
│ 24  4  headerSize（含 MAC 的头总长）                       │
│ 28  4  chunkCount                                       │
│ 32  4  chunkSalt（随机 u32，参与 nonce）                   │
│ 36  2  trackCount                                       │
│ 38  2  reserved = 0                                     │
│ 40  8  totalDurationUs（媒体总时长，blob 为 0）             │
├────────────────────────────────────────────────────────┤
│ track 记录 × trackCount（每条 28 + 4 + csdLen 字节）        │
│  0  1  trackId（0=video, 1=audio）                       │
│  1  1  codec（0=H264 1=H265 2=AAC 255=OTHER）            │
│  2  2  reserved                                         │
│  4  4  timescale                                        │
│  8  8  durationTs                                       │
│ 16  2  width / 18 2 height（视频）                        │
│ 20  2  sampleRate / 22 2 channels（音频）                 │
│ 24  4  reserved                                         │
│ 28  4  csdLen，随后 csdLen 字节 csd                        │
│     csd：H264/H265 = Annex-B 起始码 SPS/PPS；              │
│          AAC = AudioSpecificConfig                       │
├────────────────────────────────────────────────────────┤
│ chunk 表 × chunkCount（每条 20 字节）                      │
│  0  8  offset（密文在文件中的绝对偏移）                      │
│  8  4  size（密文长度，含 16B GCM tag）                    │
│ 12  8  startUs（块内最小展示时间，微秒；blob=0）             │
├────────────────────────────────────────────────────────┤
│ 可选内嵌封面记录（仅当 flags bit3=HAS_COVER 置位，定长 16B）│
│  0  8  coverOffset（封面密文在文件中的绝对偏移）            │
│  8  4  coverSize（封面密文长度，含 12B nonce + 16B tag）   │
│ 12  1  coverMime（0=JPEG 1=PNG 2=WEBP）                  │
│ 13  3  reserved = 0                                      │
├────────────────────────────────────────────────────────┤
│ MAC（32 字节）：HMAC-SHA256(Kh, 前面所有字节)               │
├────────────────────────────────────────────────────────┤
│ [可选：封面密文（nonce(12) ‖ AES-GCM(K_cover, cover)）]    │
│ chunk 0 密文 ‖ chunk 1 密文 ‖ …                          │
└────────────────────────────────────────────────────────┘
```

### 2.1 chunk 加密

```
nonce = chunkSalt(4B) ‖ I2OSP(chunkIndex, 8)        // 同 key 永不重复
aad   = "EAV1" ‖ fileUuid(16) ‖ I2OSP(chunkIndex, 4) // 绑定文件与位置
ciphertext = AES-256-GCM(Kc, nonce, aad, plaintext)  // 输出 = 密文 ‖ tag(16)
```

- **chunk 按视频关键帧（GOP 边界）切分，并按时间窗对齐音画**（M1c remux 实现）：每个 chunk 包含同一 GOP 时间窗 `[startUs[i], startUs[i+1])` 内的视频与音频样本，块首为视频 IDR 帧，块内其余样本按 `dtsUs` 稳定归并 → 每块音画自包含、可独立解码，拖动 = 二分查找 chunk 表 + 单块 Range 请求；
- AAD 绑定阻止跨文件替换与块重排；
- blob 模式（图片/音频）：整个负载一个 chunk，`FLAG_BLOB` 表示 chunk 明文不做样本分帧。

### 2.2 chunk 明文内的样本分帧（媒体文件）

```
样本 = trackId(1) || flags(1, bit0=keyframe) || ptsUs(8, 有符号大端) || length(4, 大端) || payload(length)

ptsUs 为样本展示时间（微秒，绝对值）：Extractor 需逐样本时间戳，块内时间无法从 startUs
可靠插值（VFR/丢帧会漂），故直接入帧。（v0 变更：早期 6 字节分帧已废弃，14 字节为准）
chunk 明文 = 样本 ‖ 样本 ‖ …（按存储序，块首样本为视频关键帧）
```

payload 保持原编码访问单元（不解码不重编码）：
- **H.264 / H.265**：Annex-B 起始码分隔 NALU（`00 00 00 01 || nalu ...`，remux 入库时将 MP4 中的 AVCC/HVCC 长度前缀转为起始码，与 track `csd` 形态保持一致，解码器可直接消费）；
- **AAC**：原始帧（与 track `csd` 中的 AudioSpecificConfig 配套）。

### 2.3 内嵌封面加密（M4）

封面图允许来自外部海报或抽帧，为保证 `.eav` 单文件完整自包含而嵌入容器内；无封面时 `FLAG_HAS_COVER=0`，二进制布局与旧版完全一致：

```
K_cover    = HKDF-Expand(prk = Kc, info = "eav-cover-key" || fileUuid, L = 32)
aad_cover  = "EAV1-COVER" || fileUuid(16)
cover_blob = nonce(12B 随机) || AES-256-GCM(K_cover, nonce, aad_cover, coverBytes)
```

### 2.4 视频进度预览图包（EAVP，独立加密文件，M4）

拖动进度条预览画面所需的抽帧图集不嵌入 `.eav`，而是由服务端预处理打包为单个独立加密文件 `<id>.preview.eavp`，避免拖动过程中持续发起网络请求，并随视频自动缓存（`cacheDir`）或用户保存（`filesDir`）落盘：

```
明文 EAVP 打包格式（大端）：
  0   4  magic "EAVP"
  4   1  version = 0
  5   3  reserved = 0
  8   2  frameWidth (u16)
  10  2  frameHeight (u16)
  12  4  frameCount (u32)
  16  16*frameCount  索引表：[timeUs(8) | offset(4) | size(4)]（timeUs 升序）
  ... 各帧原始 JPEG 字节拼接

整包加密格式：
  K_preview   = HKDF-Expand(prk = Kc, info = "eav-preview-key" || fileUuid, L = 32)
  aad_preview = "EAV1-PREVIEW" || fileUuid(16)
  preview_enc = nonce(12B 随机) || AES-256-GCM(K_preview, nonce, aad_preview, plainEavp)
```

---

## 3. HTTP API（Ktor 服务端）

除注明外均需 `Authorization: Bearer <token>`；登录口令单用户配置。

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/auth/login` | `{"password":…}` → `{"token":…}`（24h 有效） |
| PUT | `/api/me/pubkey` | `{"publicKey": base64(32B X25519)}` 注册设备公钥（绑定登录态） |
| GET | `/api/me/pubkey` | 查询已注册公钥 |
| GET | `/api/library` | 媒体列表（id/title/kind/size/payloadSize/createdAt/durationMs/hasCover/hasPreview） |
| POST | `/api/ingest` | multipart：`title`、`kind(image\|audio)`、`file`、可选 `cover`；服务端生成 Kc、加密入库。`video` 返回 400 并引导走 `/api/uploads` 会话上传 |
| GET | `/api/files/{id}/header` | 明文头二进制（`application/octet-stream`，含 chunk 表、可选 coverRecord 与 MAC） |
| GET | `/api/files/{id}/key` | `{"envelope": base64(80B HPKE 信封)}` |
| GET | `/api/files/{id}/data` | 密文；支持 `Range: bytes=a-b`（单区间，206 + Content-Range；越界 416） |
| GET | `/api/files/{id}/cover` | 内嵌加密封面切片（从 `.eav` 按 `coverRecord` 偏移直接切片返回，无封面 404） |
| GET | `/api/files/{id}/preview` | 独立加密进度预览图包（`<id>.preview.eavp`，无预览包 404） |

`{id}` = 容器内 fileUuid 的 hex（32 字符）。

### 3.0 上传通道（断点续传）

小文件可用 `POST /api/ingest`（multipart，整体进内存）；大文件走会话式上传：

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/uploads` | 签发会话。头 `Idempotency-Key: <UUID>`，体 `{filename, size, kind}` → 201 新建 / 200 重放（返回 `uploadId/chunkSize/chunks/receivedBytes/expiresAt`） |
| GET | `/api/uploads/{id}` | 状态；`receivedBytes` 即续传起点（向下取整到块边界重写半块） |
| PUT | `/api/uploads/{id}/chunks/{i}` | 原始字节写入第 i 块（服务端定长 4 MiB，末块取余）；按 offset 定位，**同块重写幂等** |
| POST | `/api/uploads/{id}/complete` | 校验收齐 → 流式加密入库 → 返回 `MediaEntry`；READY 后重复调用幂等 |
| DELETE | `/api/uploads/{id}` | 取消并清理暂存（已完成的会话 409） |

状态机与约束（沿用 updater-server 上传基建模式，差异见括注）：

```
UPLOADING ──complete 收齐──▶ VERIFYING ──加密入库──▶ READY ──▶ （暂存 .part 删除）
    │                          │ 崩溃恢复：加载时回退为 UPLOADING
    └──超时/失败──▶ FAILED（重发会话）
```

- **租约**：24h 过期（410 `UPLOAD_EXPIRED`），过期后同幂等键重发即重建新会话；
- **限流**：令牌桶，签发 10 突发/20 每分，固化 5 突发/30 每分（429 + `Retry-After`）；
- **上限**：`EAV_MAX_UPLOAD_BYTES`（默认 8 GiB）；blob 类（image/audio 单 chunk 封装）
  额外受 chunk 表 u32/Int 限制为 2 GiB−16；video 按 GOP 多 chunk 封装（M1c 已实现），仅受总大小限制；
- **错误格式**：`{"error":{"code","message","retryable"}}`，code 取自
  `INVALID_REQUEST / NOT_FOUND / STATE_CONFLICT / UPLOAD_EXPIRED / INCOMPLETE /
   CHUNK_SIZE_MISMATCH / IDEMPOTENCY_CONFLICT / FILE_TOO_LARGE / RATE_LIMITED / NOT_IMPLEMENTED`；
- **与 updater-server 的差异**：其文件体经预签名 URL 直传 R2（服务端不见字节），本服务必须
  取明文加密，故改为分块上传本地暂存，`complete` 才是"校验+固化"（updater 的 HEAD+条件复制）；
  其余（幂等键、状态机、租约、限流、错误分类、过期清理）保持同构。

### 3.1 播放时序

```
Client                                Server
  │ POST /auth/login                   │
  │──────────── token ────────────────▶│
  │ GET /library                       │
  │◀──── 列表 ────────────────────────│
  │ GET /files/{id}/header             │  ← 明文头（无敏感信息，可缓存）
  │◀──── 头+chunk表+MAC ──────────────│
  │ GET /files/{id}/key                │
  │◀──── HPKE(Kc → pkR) ─────────────│  ← 解封得到 Kc（Keystore 私钥）
  │ GET /files/{id}/data (Range)       │  ← 按 chunk 边界拉密文，顺手写本地缓存
  │◀──── 密文 chunk ──────────────────│
  │ 本地: GCM 解密 → Media3 解码渲染     │
```

---

## 4. 播放管线（Android，M2 设计）

两层抽象，流式与缓存共用：

```
ChunkSource（接口）
 ├─ HttpChunkSource：HTTP Range 拉密文，边读边写缓存文件
 └─ FileChunkSource：读本地 .eav 缓存（离线）

DecryptingDataSource（media3 DataSource）
   对上层呈现"逻辑明文文件" = [明文头][chunk0 明文][chunk1 明文]…
   逻辑偏移 → 所属 chunk → （缺失则）取密文 → GCM 解密 → 拷贝
   每个 chunk 明文长度 = 密文 size − 16，映射确定

EavExtractor（media3 Extractor）
   sniff 读 magic → 解析头构造 MediaFormat（csd 来自 track 记录）
   → SeekMap（chunk 表 startUs 二分）→ 逐样本输出
   → Media3 负责音画同步、音频轨、Surface 渲染
```

要点：
- 解密完全藏在 DataSource 里，Extractor 面对的是普通明文流，职责清晰；
- seek：目标 us → 二分 chunk 表 → 逻辑偏移 → DataSource 定位（必要时发 Range）；
- 缓存命中时 `FileChunkSource` 直接本地读，两条路径对上层透明。

---

## 5. 版本与兼容性

- `version` 字段独立于文档版本；解析器对未知 version 拒绝（fail-fast）；
- 前缀 48 字节固定，track/chunk 记录定长 + TLV 式 csd，扩展时靠 `trackCount/chunkCount` 与 reserved 位；
- 单 chunk 偏移按 8 字节存储，文件理论上限 2^63；当前实现（Java 数组缓冲）限制单文件 < 2GiB，M5 起改用流式读写解除。

## 6. 已知边界（刻意不防）

1. 已解锁设备的屏幕录制（可选增强：`FLAG_SECURE` 水印/防截屏，M5 讨论）；
2. 客户端内存中的 Kc（播放必需）；
3. 服务端拥有 Kc 明文（能解就是信任边界）；
4. 单用户模型：没有多用户权限与吊销体系。
