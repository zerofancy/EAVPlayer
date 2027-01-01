# EAVPlayer 里程碑规划（Milestones）

状态标记：✅ 完成 · 🚧 进行中 · ⬜ 未开始
更新日期：2026-12-30

总路线：**规格 → 核心库 → 服务端 → 视频入库 → 播放 → 流式 → 缓存/离完善化**
每个里程碑结束时项目都处于「可构建、测试全绿、可演示」的状态。

---

## ✅ M0 — 规格与骨架

**目标**：先想清楚再写码，建立可迭代的工程结构。

- [x] `docs/EAV-SPEC-v0.md`：容器二进制布局、密钥层级、HTTP API、播放管线
- [x] Gradle 多模块骨架（eav-core / eav-cli / server / app）
- [x] 统一工具链：Gradle 9.6.0 wrapper + AGP 9.5.3 + Kotlin 2.5.0 + Version Catalog + JVM target 17（M0 初始 8.14.3/8.13.2/2.2.21，后续已统一升级）
- [x] README：架构说明、快速开始、里程碑清单

**验收**：`./gradlew projects` 正常列出 4 个模块。

---

## ✅ M1a — 核心库 eav-core

**目标**：密码学与容器格式全部有实现、有测试。

- [x] HKDF（RFC 5869）+ HMAC-SHA256
- [x] HPKE Base 模式（RFC 9180）：DHKEM(X25519, HKDF-SHA256) + AES-256-GCM
  - [x] `HpkeRfc9180Test`：Appendix A.1 官方向量逐层比对（DeriveKeyPair/Encap/KeySchedule/Seal）
  - [x] 篡改检测：密文、enc、info、aad 不匹配均抛 `AEADBadTagException`
- [x] `ChunkCipher`：per-chunk AES-256-GCM，nonce = salt‖index，AAD 绑定 fileUuid+index
- [x] EAV 容器读写：48B 前缀 + track 记录 + chunk 表 + HMAC 头部认证
- [x] 样本分帧（trackId|flags|len|payload）+ blob（图片/音频）整体封装
- [x] eav-cli：`keygen` / `encrypt` / `inspect`（ffmpeg 生成的 PNG 冒烟通过）

**验收**：`./gradlew :eav-core:test` 16 个测试全绿；CLI 加密后 `inspect` 能验 MAC 并解出 PNG magic。

---

## ✅ M1b — 服务端 server（Ktor）

**目标**：完整的密钥分发与密文流服务，E2E 测试覆盖全部密码学协同。

- [x] 登录（单用户口令 → Bearer token，24h 过期）
- [x] 公钥注册 `PUT /api/me/pubkey`（绑定登录态，防公钥替换）
- [x] 入库 `POST /api/ingest`（blob 模式：图片/音频）
- [x] `GET header`（明文头+chunk 表+MAC）/ `GET key`（HPKE 信封 80B）/ `GET data`（Range 206/416）
- [x] content key 静态加密（master.key + AES-GCM 包一层）
- [x] `ApiSmokeTest` 端到端：登录→注册→入库→解封→验 MAC→解密比对→Range
- [x] 真实 HTTP 冒烟（curl 起服全流程）

**验收**：`./gradlew :server:test` 绿；curl 脚本全流程状态码与字节数符合预期。

---

## ✅ M1d — Android 骨架 app

**目标**：设备侧密钥与网络链路先通，播放器占位不阻塞。

- [x] `DeviceKeyManager`：X25519 软件私钥 + Android Keystore AES-GCM 信封加密落盘
- [x] `ApiClient`（Ktor CIO 引擎，避开 okhttp5 的 compileSdk 37 约束）
- [x] 控制台 UI：登录 → 生成/注册公钥 → 刷新媒体库 → **拉取第一条完成全链路解密验证**
- [x] `EavExtractor` 占位（接口签名对齐 Media3，`read(ExtractorInput, PositionHolder)`）
- [x] `./gradlew :app:assembleDebug` 出包

**验收**：APK 构建成功；（需真机/模拟器）控制台第 4 步显示"全链路验证通过"。

---

## ✅ M1e — 文件上传基建（断点续传）

**目标**：GB 级文件可靠上行，为 M1c 视频入库与 M3 流式打底（参照 updater-server 上传基建）。

- [x] eav-core `EavBlob.encryptStream`：流式加密（O(缓冲) 内存），大小不匹配即拒
- [x] 会话式上传 API：签发（Idempotency-Key 幂等）/ 状态 / 分块 PUT（offset 幂等）/ complete / 取消
- [x] 状态机 UPLOADING → VERIFYING → READY|FAILED，24h 租约，崩溃恢复回退 UPLOADING
- [x] complete = 收齐校验 + 流式加密入库（与 multipart 入口共用 `MediaService.ingestStream`）
- [x] 令牌桶限流（429 + Retry-After）、错误分类 JSON、过期会话与暂存清理
- [x] Android `ApiClient.upload`：幂等键按文件指纹派生 → 自动从 receivedBytes 续传 + 进度回调
- [x] E2E 测试：签发/重放/冲突、分块幂等与续传、提前 complete 409、入库解密比对、取消清理、过期语义

**验收**：`./gradlew :server:test` 全绿（含 UploadFlowTest 全链路解密比对）。

---

## ✅ M1c — 视频入库（MP4 remux）

> **验收记录（2026-12-20）**：真实文件 629,120,400B（H.264 720p23.976 + AAC，44min16s）remux 用时 ~6s：
> videoSamples=63690 / audioSamples=124519 与 ffprobe `nb_frames` **精确一致**，
> durationUs=2656405333 与 ffprobe 时长**精确一致**，chunks=1327 = stss 同步点数，
> keyframeChunks=1326（块 1..n 均以 IDR 起始），头部 HMAC 校验通过，
> 输出大小 = 样本字节 + 分帧(6B×188209) + GCM tag(16×1327) + 头(26727) **逐字节核算吻合**。
> 自动化：`EavRemuxTest`（ffmpeg 样例逐样本字节比对）+ `VideoUploadTest`（服务端视频上传全链路）。

原始规划：

**目标**：`encrypt --kind video` 可用，产出真正可播放的 EAV 视频文件。

- [x] 最小 MP4 解封装：box 遍历（moov/trak/stbl），读 `stsd/stts/stsc/stsz/stco|co64/stss/ctts`
- [x] 提取 csd：avcC/hvcC → Annex-B（起始码分隔）；esds → AudioSpecificConfig
- [x] 双轨样本合并：按文件偏移序（交错序）合并各轨样本
- [x] 按视频关键帧（stss）切 chunk：块首样本 = IDR，块内按存储序分帧
- [x] 写 EAV：track 记录（timescale/duration/csd）、chunk 表（offset/size/startUs）
- [x] CLI `encrypt --kind video --in x.mp4 --out x.eav`；服务端 `POST /api/ingest` 放开 video
- [x] 测试：ffmpeg 生成带 B 帧/双轨/多 GOP 的样例，roundtrip 验证样本数、时长、关键帧位置与 ffprobe 一致

**验收**：CLI 产出的 `.eav` 用 `inspect` 能列出正确 chunk 数与样本分帧统计，数据与 ffprobe 对账一致。
（真正"看见画面"要到 M2，但 M1c 结束时数据层必须完全正确。）

**风险提示**：MP4 的 edit list（elst）、ctts 版本 1 有符号偏移、多 chunk 交错（stsc）是三个易错点，样例测试要覆盖。

---

## ✅ M2 — 本地文件播放（第一个"动起来"里程碑）

> **验收记录（2026-12-20）**：
> - **根因与修复**：此前模拟器 `c2.goldfish.h264` 解码器收不到输出帧，根因为两处格式不匹配：
>   1. MP4 `mdat` 中 H.264/H.265 样本为 AVCC/HVCC 长度前缀形态，而轨道 `csd` 为 Annex-B 起始码形态；
>      修复：`Mp4Parser` 解析 `avcC`/`hvcC` 的 `nalLengthSize`，`EavRemux` 入库时统一转为 Annex-B 起始码分隔（不重编码），同步更新 `docs/EAV-SPEC-v0.md` §2.2。
>   2. `EavExtractor` 原本把 H.264 的 SPS+PPS 拼在单个 `csd-0` 中，未按 NALU 拆成 `csd-0`/`csd-1`（与 Media3 `Mp4Extractor` 不一致）；
>      修复：H.264 按起始码拆分为 `csd-0`/`csd-1`，H.265 保持单个合并 `csd-0`（与 Android `video/hevc` / Media3 `HevcConfig` 一致）。
> - **模拟器实测（AVD `eavtest`，`full.eav` 629MB，H.264 720p23.976 + AAC，44:16）**：
>   - 起播正常出画并持续推进：`00:00 → 00:09 → 00:17`，SurfaceView BLAST 层以 `23.98 Hz` 持续刷新视频帧；
>   - 拖动（seek）正常：前向拖至 `06:34`、`22:08`（中点），后向拖至 `04:41`，拖动后视频帧时间戳持续推进、音频 `AudioTrack` 正常播放（全片 44:17 播放实测 `xruns=0`）、`logcat *:E` 无异常；
>   - 播放管线（`EavExtractor` / `EavDataSource` / 播放页）诊断探针已全部移除，并已收口为纯 Jetpack Compose 单 Activity（`MainActivity` + `PlayerScreen`）。
> - **自动化测试（40 个全绿）**：`eav-core` 25（含新增 `AvccSampleToAnnexBTest` 7 个 + `EavRemuxTest` Annex-B 逐样本断言）、`server` 4、`app` 11（含 `FormatDiffTest` csd 逐字节与 Annex-B 回归断言、`EavDataSourceTest`、`EavExtractorTest`、`ExoPlayerFlowSimulationTest`、`RealFileDataSourceTest`）。

**目标**：Android 上播一个 `.eav` 文件，音画同步、可拖动。

- [x] **格式前置变更**：
  - 样本分帧 6B → 14B（加入 `ptsUs`）——Extractor 需逐样本时间戳，块内时间无法从 `startUs` 可靠插值（VFR/丢帧）
  - 视频样本入库统一 AVCC/HVCC → Annex-B（与 `csd` 形态一致）；均已同步 SPEC §2.2 与全部测试
- [x] `EavDataSource`：把密文文件呈现为"逻辑明文文件"（header ‖ chunk 明文…，
  明文长度 = 密文 size − 16），打开时用 contentKey 校验头部 MAC，单块内存缓存，
  二分定位 + 跨块拼接；M3 换 HttpChunkSource 实现同一 `DataSource` 接口即可
- [x] `EavExtractor` 实现：
  - 读头 → 各轨 `Format`（H.264 拆分 `csd-0`/`csd-1`、H.265 合并 `csd-0`、AAC ASC）→ `endTracks`
  - `EavSeekMap`：chunk 表 `startUs` 二分 → 逻辑字节偏移（`SeekPoint(timeUs, position)`）
  - 逐样本：14B 分帧 → `sampleData`/`sampleMetadata`（pts + KEY_FRAME 标志）
  - `seek(position, timeUs)`：position==0 重读头；否则输入必在块首，顺序读续上
- [x] 单 Activity 纯 Jetpack Compose UI（`MainActivity` + `ConsoleScreen` + `PlayerScreen`）：
      Media3 `ProgressiveMediaSource.Factory` + `PlayerSurface`（`media3-ui-compose`），
      Compose 播放控制栏（播放/暂停、±10s、拖动进度条、时间显示、返回与横屏全屏控制）+ `.key` sidecar 本地播入口
- [x] JVM 单测（`app` 11 个 + `eav-core` `AvccSampleToAnnexBTest` 7 个）：
  逻辑流逐字节、跨块小缓冲读、seek 切片、错钥拒绝、截断容错、
  Format/csd 逐字节对账、样本顺序/pts/关键帧/Annex-B 起始码、seekMap 时间→偏移、seek 后不重读头、sniff 拒绝
- [x] 模拟器端到端播放与拖动验收（AVD `eavtest`）+ 移除所有诊断探针

**验收**：M1c 的样例视频在真机/模拟器上播放、拖动、音画同步正常。

---

## ✅ M3 — 流式播放

> **验收记录（2026-12-26）**：
> - **真机实测（`NX888J`，Android 17 / API 37，局域网 4.86 GB / 65:40 婚礼录像 `1620×1080 H.264 + AAC`，788 chunks）**：
>   - 首帧起播正常出画、音画同步；
>   - 跨全片 9 个位置（含 `02:10`、`15:55`、`33:05`、`46:40`、`55:55`、`63:00`，覆盖 >4 GiB 64-bit Range 偏移）连续拖动均秒播，每次仅按需拉取目标窗口约 6～7 块；
>   - SQLite + Room（`eav_player.db`）实时登记 65/788 块（382 MiB），全程零 OOM、零 `ExoPlaybackException` / `StuckPlayerException`。
> - **实测暴露并根治的问题**：
>   1. `DeviceKeyManager` 加密 X25519 私钥时手动传入 IV 触发 Android Keystore `Caller-provided IV not permitted` → 改为 Keystore 自动生成随机 12B IV 并显式指定 AES-256；
>   2. `EavRemux` 原按 MP4 偏移合并双轨导致非紧交错 MP4 音画分块错位 → 改为按视频 GOP 时间窗对齐归桶音频并按 `dtsUs` 稳定归并，同步更新 `docs/EAV-SPEC-v0.md` 与 `EavRemuxTest` 回归测试；
>   3. 服务端 `/api/files/{id}/data` 改为 64 KiB 流式写出、`MediaItemDto` 剥离内部 `wrappedKey`；客户端 `HttpChunkSource` 限制异步写盘字节预算（24 MiB）并为 ExoPlayer 配置 10～20s 流式 `DefaultLoadControl`。
> - **自动化测试（48 个全绿）**：`eav-core` 26（新增非交错 MP4 时间窗对齐用例）、`server` 4（新增流式 Range / 不暴露 `wrappedKey` 断言）、`app` 18（含真实 SQLite+Room `RoomMediaCacheStoreTest` 2 个 + `HttpChunkSourceTest` 5 个，覆盖 4.86 GB 跨 >2 GiB 偏移 Seek、预读与 GCM 损坏自愈）。

**目标**：不落地整文件，边下边播，拖动走 Range（缓存元数据存储采用 SQLite + Room）。

- [x] SQLite + Room 缓存存储层（`EavDatabase`：`cached_media` + `cached_chunk` 外键表，`RoomMediaCacheStore`：内存 `BitSet` 热命中 + 稀疏密文落盘 + Room 事务登记 + 缓存丢失自愈）
- [x] `ChunkSource` 抽象（`FileChunkSource` / `HttpChunkSource`）与 `EavDataSource` 解耦，与 M2 零改动共用 `EavExtractor`
- [x] `ApiClient.readDataRange` + `HttpChunkSource`：按 chunk 边界发 `Range`，预读后续 2 块（缓冲 2~3 块），Seek 时取消过期预读
- [x] 播放中异步写缓存（密文按原偏移落盘 + Room 登记 `cached_chunk`）与 GCM tag 损坏自动失效回源重拉
- [x] 单 Activity 纯 Compose 接入（`ConsoleScreen` 远程媒体库列表与实时 Room 缓存进度、`PlayerScreen` 远程流式起播与缓存状态标签）
- [x] JVM 单测（`RoomMediaCacheStoreTest` 2 个 + `HttpChunkSourceTest` 5 个，真实 SQLite + Room，含 4.86 GB 婚礼视频跨 2 GiB 偏移 Range Seek 对账）
- [x] 真机局域网端到端实测验收（`NX888J`，4.86 GB 视频起播、全片任意拖动与 Room 缓存全部通过）

**验收**：局域网下从头播 1GB+ 视频，首帧 < 1s，拖动到任意位置 < 500ms 起播（局域网）。

---

## ✅ M4 — 缓存回放 / 离线与完善

> **实现与验收记录（2026-12-30）**：
> - **格式与协议升级**（已同步 [EAV-SPEC-v0.md](EAV-SPEC-v0.md)）：
>   - 容器内嵌加密封面：`flags` 新增 `FLAG_HAS_COVER (0x08)`，明文头 chunk 表后附 16B `coverRecord`（受头部 HMAC 保护），封面密文使用 `HKDF(Kc, "eav-cover-key" || fileUuid)` 加密紧跟 header 写入，完全向后兼容旧版无封面 `.eav`；`eav-cli` 支持 `--cover <image>` 嵌入任意封面；
>   - 独立加密视频进度预览图包（`<id>.preview.eavp`）：服务端按时长自适应间隔用 `ffmpeg` 抽帧并打包为紧凑二进制 `EAVP`，使用 `HKDF(Kc, "eav-preview-key" || fileUuid)` 整包 AES-256-GCM 加密；播放页进入后一次性异步拉取并落盘密文，拖动进度条与左右滑手势全程二分查帧零网络请求。
> - **双层本地存储（Room Schema v1 → v2 无损迁移）**：
>   - 自动缓存（`cacheDir/eav-cache/`）：播放时边下边存（含 `.eav.cache`、`.preview.eavp`、封面密文），支持可配置容量的 LRU 自动淘汰（豁免活跃媒体）；
>   - 手动保存（`filesDir/eav-saved/`）：用户主动离线保存完整 `.eav`（含内嵌封面区）+ `.preview.eavp`，永久保留不参与 LRU，支持自动缓存一键转存、断点续传、取消与手动管理；
>   - 离线/在线直连 `FileChunkSource`：已完整保存或缓存的媒体直接本地 TEE/Keystore 解封信封并走 `FileChunkSource` 零网络起播。
> - **设备密钥升级**：API 33+ 优先在 `AndroidKeyStore`（TEE）内生成 X25519 密钥对，通过 `KeyAgreement("X25519", "AndroidKeyStore")` + `Hpke.decapFromDh` 在硬件内完成 DH，私钥不出安全硬件，并兼容 API < 33 与旧版软件信封平滑过渡。
> - **正式纯 Compose 单 Activity UI**：三标签底部导航（媒体库 / 离线缓存 / 设置与折叠开发者工具）、Coil 3 自定义 `EavCoverFetcher` 内存解密封面（禁用明文磁盘缓存）；播放页新增左右滑进度（联动悬浮预览图）、左滑亮度、右滑音量、双击控制、倍速（`0.5x–2.0x`）与画面比例切换（适应 / 裁剪 / 16:9 / 拉伸）。
> - **测试与真机端到端验收（`P0110`，Android 17 / API 37，`911Mothers_2010W-480p.mp4` 66 MiB / 09:54）**：
>   - 全量构建与单元测试全绿（`./gradlew :eav-core:test :eav-cli:build :server:test :app:testDebugUnitTest :app:assembleDebug`）；
>   - 服务端入库实测 2.51s：`header=3064B`、内嵌封面密文 `7858B`、全片进度预览包密文 `265490B`（259 KiB），`/cover` 与 `/preview` 全程纯密文；
>   - **真机发现并根治问题**：AndroidKeyStore 注册的 X25519 密钥协商算法名为 `"XDH"`（而非 Conscrypt 的 `"X25519"`），修复 `DeviceKeyManager` 优先使用 `KeyAgreement.getInstance("XDH", "AndroidKeyStore")` 后硬件 TEE 解封全链路通过；
>   - **真机实测通过**：设置页确认 `AndroidKeyStore TEE X25519（私钥不出硬件）`；媒体库内嵌加密封面正常解密显示；播放出画流畅，左右滑手势实时展示悬浮预览图（`00:25 / 09:54 (+21s)`）且松手秒跳；点击保存到本地后自动搬迁并补齐至 `files/eav-saved/`（66M `.eav` + 259K `.preview.eavp`，`cache/` 无任何明文图片）；停服断网并强杀冷启动 App 后进入「离线缓存」页直连 `FileChunkSource` 播放（右上角显示 `已保存 · 离线`），`logcat *:E` 零异常。

- [x] 双层本地缓存与离线回放：`cacheDir` LRU 自动淘汰 + `filesDir` 手动永久保存 + 已缓存/已保存直走 `FileChunkSource`（离线可播）
- [x] 容器内嵌加密封面（`FLAG_HAS_COVER` + `coverRecord` + `GET /api/files/{id}/cover` + `eav-cli --cover`）与独立加密进度预览图包（`EAVP` + `GET /api/files/{id}/preview` + 随缓存/保存落盘）
- [x] 设备密钥升级：API 33+ 在 AndroidKeyStore 内生成 X25519（TEE），`decap` lambda 换成 `KeyAgreement("X25519", "AndroidKeyStore")` + `Hpke.decapFromDh`，私钥不出安全硬件
- [x] 正式媒体库 UI：三标签纯 Compose 导航、加密封面 Coil 3 自定义 Fetcher 内存解密（零明文落盘）、本地离线与缓存管理页
- [x] 播放页增强（纯 Compose + `PlayerSurface`）：音量/亮度/滑动快进手势（联动拖动预览图悬浮窗）、双击控制、倍速与画面比例切换

**验收**：飞行模式下播放已保存/已缓存视频；抓包看不到明文内容、封面、预览图与密钥。

---

## ✅ 应用更新服务接入（2027-01-02）

**目标**：Android 客户端接入私有更新服务 [zp.ntutn.top](https://zp.ntutn.top)，支持应用内检查更新、下载校验与安装；并提供可复用的发布脚本。

- [x] 在更新服务注册软件 `eavplayer`（展示名 `EAVPlayer`）并签发发布 Token（365 天、含 R2 权限；明文仅存于被忽略的 `local.properties`，不入库）
- [x] 客户端接入 KMP Updater `v0.6.0`（JitPack）：按已安装 `versionCode` 比较，仅 64 位进程启用
- [x] 设置页「应用更新」卡片：当前版本、手动检查更新、启动时自动检查开关（`AppPreferences.autoCheckUpdates`，默认开启）
- [x] 发现新版本后应用内流式下载（SHA-256 校验）并交给系统安装，含安装权限引导与浏览器下载回退（`AndroidUpdateHost` 挂载在应用根）
- [x] 版本升级至 `0.2.0`（`versionCode 2`）
- [x] `scripts/publish_release.py`：APK 经 R2 直传 + 幂等分发发布，读取 `CHANGELOG.md` 版本分节作为更新说明
- [x] 发布首个版本：distributionId `50` / packageId `62`，R2 `eavplayer-0.2.0.apk`（29,240,479 B，SHA-256 `a97471cd1078da52395830a05ac6fa6002ab6bff4f03cb98db9eb36cd427dbdf`）
- [x] 验证：`GET /api/v1/updates?software=eavplayer&os=Android&arch={ARM64,X86_64}&packageType=apk` 均返回 200 且 versionCode=2；下载文件 SHA-256 与发布值一致；真机 `NX888J` 安装 0.2.0 后设置页显示当前版本、手动检查提示「当前已是最新版本」；全量验收基线通过（`:eav-core:test :eav-cli:build :server:test :app:testDebugUnitTest :app:assembleDebug`）
- [x] 首个正式签名发布（0.2.1 / `versionCode 3`）：接入 Gradle Keyring release 签名（共享 keystore `~/.android/keystores/ntutn.top`、别名 `key0`，密码存系统钥匙圈；keystore 路径/别名在本地 `local.properties`）；distributionId `51` / packageId `63`，R2 `eavplayer-0.2.1.apk`（20,783,542 B，SHA-256 `734e710d72b61b11ca06346c4f1177924fc14c22eb54303ebd67b4ce03f15d60`）
- [x] 验证：更新检测 API 返回 0.2.1（`versionCode=3`），下载文件 SHA-256 一致；Release APK 经 `apksigner` 校验为 V2 签名（证书 SHA-256 `7202b06d…`，与 `key0` 一致）；`:app:assembleRelease` 与全量验收基线通过
- [x] 签名迁移说明：0.2.0 为 debug 签名、0.2.1 为 release 签名，已安装 0.2.0 调试包的设备需先卸载再安装 0.2.1（一次），此后 release → release 可正常应用内更新

**验收**：设置页可检查更新；发布新版本后旧版客户端能发现更新并应用内下载/安装；全量测试与 `assembleDebug` 通过。

---

## ⬜ M5 — 体验与对抗增强（可选）

- [ ] 图片浏览（原图/滑动）与音频播放完整体验
- [ ] 解除 2GiB 单文件限制（流式读写替代 `ByteArray` 整块）
- [ ] 可选进阶：自研 MediaCodec 播放内核（替换 Media3，学 A/V sync）
- [ ] 可选对抗：`FLAG_SECURE` 防截屏、会话水印、播放中心跳验证（License 心跳）
- [ ] 服务端管理页（上传/删除/重加密换 key）

---

## 依赖关系与建议顺序

```
M0 ─▶ M1a ─▶ M1b ─▶ M1d
         │      │      │
         └──────┴──▶ M1c（视频入库，数据层对账）
                        │
                        ▼
                      M2（本地播放，第一次"动起来"）
                        │
                        ▼
                      M3（流式 + 边下边存）
                        │
                        ▼
                      M4（离线/Keystore TEE/正式 UI）
                        │
                        ▼
                      M5（可选增强）
```

**当前进度**：M4（内嵌加密封面 / 独立加密进度预览包 / 双层存储与 LRU / Keystore TEE X25519 / 正式三标签 UI / 播放页手势与预览图）已完成开发、全量单测与测试视频端到端验证；应用更新服务已接入（KMP Updater v0.6.0），首个正式签名版 0.2.1 已发布；下一步 M5。
