# EAVPlayer — 私有云加密媒体播放器（CS 架构学习项目）

单用户私有云媒体方案：**视频 / 音频 / 图片** 的私有加密容器（EAV）+ 流式播放 + 本地缓存回放 + 应用内更新。

- **服务端**：Kotlin + Ktor 3（认证、媒体库、HPKE 密钥分发、Range 密文流）
- **客户端**：Android（Media3 播放内核 + 自定义 EavExtractor，设备密钥管理）
- **密码学**：AES-256-GCM（内容）× HPKE / X25519（密钥分发），RFC 9180 官方向量验证
- **应用更新**：更新服务 [zp.ntutn.top](https://zp.ntutn.top)（软件内部名 `eavplayer`，KMP Updater v0.6.0）
- **协议/格式**：见 [docs/EAV-SPEC-v0.md](docs/EAV-SPEC-v0.md)；**部署**：见 [docs/DEPLOY.md](docs/DEPLOY.md)

## 模块

| 模块 | 说明 |
|---|---|
| `eav-core` | 核心库（JVM/Android 共用）：HPKE、chunk 加解密、EAV 容器读写、样本分帧 |
| `eav-cli` | 离线工具：`keygen` / `encrypt`（图片/音频/视频，支持 `--cover` 内嵌封面）/ `inspect` |
| `server` | Ktor 服务端：登录、公钥注册、断点续传上传、入库、header/key/data(Range)、封面/进度预览包分发 |
| `app` | Android 客户端（纯 Compose 单 Activity）：设备密钥（Keystore / TEE X25519）、API 客户端、流式与离线 EAV 播放器（Media3）、媒体库/离线/设置三标签 UI、应用内更新 |

## 快速开始

```bash
# 单元测试（含 RFC 9180 官方 HPKE 测试向量）
./gradlew :eav-core:test

# 服务端·本地开发（默认端口 8080，口令 changeme，数据在 ./data）
EAV_PASSWORD=changeme ./gradlew :server:run

# 服务端·生产部署（本机 systemd，端口 39571）见 docs/DEPLOY.md
./gradlew :server:shadowJar   # 产物 eavplayer-all.jar

# CLI 示例：生成密钥对、加密一张图片、检视
./gradlew :eav-cli:run --args="keygen --out pair.json"
./gradlew :eav-cli:run --args="encrypt --in photo.jpg --out photo.eav --kind image"
./gradlew :eav-cli:run --args="inspect photo.eav"

# Android（默认地址已指向公网映射 https://eavplayer.ntutn.top/）
./gradlew :app:assembleDebug

# 发布 APK 到更新服务（Token 见下方「应用更新与发布」）
python3 scripts/publish_release.py --notes-file CHANGELOG.md
```

### 访问地址

| 场景 | 地址 |
|---|---|
| **公网（安卓端开发用这个）** | `https://eavplayer.ntutn.top/` |
| 局域网 | `http://192.168.5.42:39571` |
| 本机模拟器 | `http://10.0.2.2:39571` |

Android 端为三标签（媒体库 / 离线缓存 / 设置）纯 Compose 界面：登录并注册设备公钥后即可浏览媒体库（加密封面显示）、流式起播、拖动进度（联动加密进度预览图）、保存离线回放；设置页保留折叠的开发者工具，可触发「HPKE 解封 → 头 MAC 校验 → chunk 解密 → 与服务端记录比对」全链路验证。

### 应用更新与发布

- **客户端**：接入更新服务 `https://zp.ntutn.top`（软件内部名 `eavplayer`，包类型 `apk`，按 `versionCode` 比较）。设置页「应用更新」卡片支持手动检查与启动静默检查（可在设置页关闭）；发现新版本后应用内流式下载（SHA-256 校验）并交给系统安装，也可用浏览器下载。应用内更新仅在 64 位进程（ARM64 / X86_64）启用。
- **发布**：先构建 Release APK，再执行发布脚本；版本号取自 `app/build.gradle.kts` 的 `versionCode` / `versionName`，发布说明取自 [CHANGELOG.md](CHANGELOG.md) 对应版本分节，默认发布 `app/build/outputs/apk/release/app-release.apk`。发布 Token 只从环境变量 `PUBLISH_TOKEN` 或被 git 忽略的 `local.properties` 的 `app.updatePublishToken` 读取（由 zp.ntutn.top 管理后台签发，明文仅展示一次），不入库。

  ```bash
  ./gradlew --no-configuration-cache :app:assembleRelease
  python3 scripts/publish_release.py --notes-file CHANGELOG.md
  ```

- **Release 签名**：使用 Gradle Keyring 0.2。keystore 路径 / 别名放在本地 `local.properties`（`keyringStoreFile` / `keyringKeyAlias`，本机为 `~/.android/keystores/ntutn.top`、别名 `key0`），密码存于系统钥匙圈，不进入仓库或命令行；可用 `./scripts/init-keyring-signing.sh` 初始化，CI 可注入 `SIGN_STORE_PASSWORD` / `SIGN_KEY_PASSWORD`。校验签名配置用 `./gradlew --no-configuration-cache :app:verifyReleaseSigning`，临时关闭签名用 `-PkeyringSigning=false`（产物未签名）。签名身份变更后（如 0.2.0 调试包 → 0.2.1 正式包）需先卸载旧包再安装一次，之后即可应用内更新。

## 里程碑

详细规划（含各里程碑验收标准与依赖关系）见 **[docs/MILESTONES.md](docs/MILESTONES.md)**；当前进度速览：

- [x] **M0** 规格 `EAV-SPEC-v0` + 项目骨架
- [x] **M1a** eav-core：HPKE(X25519) + RFC 向量测试；chunk GCM；容器读写；blob 加密；CLI（keygen/encrypt/inspect）
- [x] **M1b** 服务端：认证 / 公钥注册 / 入库(blob) / header / key / data(Range) + E2E 冒烟测试
- [x] **M1d** Android 骨架：设备密钥管理（Keystore 信封）/ API 客户端 / 全链路验证控制台（播放器为占位）
- [x] **M1e** 断点续传上传：会话式上传（幂等键 / 分块 PUT / complete / 限流 / 过期清理）+ 流式加密入库
- [x] **M1c** 视频入库：MP4 remux（解析 moov/sample table，按 GOP 切 chunk，提取 csd）→ CLI `encrypt --kind video` + 会话上传视频
- [x] **M2** Android 本地播放：`EavDataSource` + `EavExtractor` 接入 Media3（解密、音画同步、拖动验收通过）
- [x] **M3** 流式播放：`HttpChunkSource`(Range) + SQLite/Room 边下边写缓存 + 拖动进度条（真机 4.86 GB 验收通过）
- [x] **M4** 缓存回放 / 离线模式：内嵌加密封面（`FLAG_HAS_COVER`）、独立加密进度预览图包（EAVP）、`cacheDir` LRU + `filesDir` 手动保存、Keystore TEE X25519、正式三标签 Compose UI 与播放页手势
- [x] **应用更新服务**：接入 `zp.ntutn.top`（KMP Updater v0.6.0：设置页检查更新 / 启动静默检查 / 应用内下载与 SHA-256 校验 / 系统安装），首个正式签名版 0.2.1 已发布
- [ ] **M5** 图片/音频完整浏览体验、解除 2GiB 单文件限制；（可选）自研 MediaCodec 播放内核、防截屏水印（★ 当前下一步）

## 设计要点（详见规格文档）

1. **chunk 按关键帧切**：每块独立解码，拖动 = 二分 chunk 表 + HTTP Range；
2. **流式与缓存统一**：DecryptingDataSource 把密文呈现成"逻辑明文文件"，上层无感知；
3. **AAD 绑定**：chunk 密文绑定 `fileUuid + chunkIndex`，防跨文件替换与重排；
4. **密钥三层**：master key（服务端静态）→ content key（每文件）→ 设备公钥 HPKE 封装下发；
5. **公钥注册绑定登录态**：防止"带自己的公钥来骗 key"的替换攻击。
