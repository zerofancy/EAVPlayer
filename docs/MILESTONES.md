# EAVPlayer 里程碑规划（Milestones）

状态标记：✅ 完成 · 🚧 进行中 · ⬜ 未开始
更新日期：2026-12-20

总路线：**规格 → 核心库 → 服务端 → 视频入库 → 播放 → 流式 → 缓存/离完善化**
每个里程碑结束时项目都处于「可构建、测试全绿、可演示」的状态。

---

## ✅ M0 — 规格与骨架

**目标**：先想清楚再写码，建立可迭代的工程结构。

- [x] `docs/EAV-SPEC-v0.md`：容器二进制布局、密钥层级、HTTP API、播放管线
- [x] Gradle 多模块骨架（eav-core / eav-cli / server / app）
- [x] 统一工具链：Gradle 8.14.3 wrapper + AGP 8.13.2 + Kotlin 2.2.21 + JVM target 17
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

## ⬜ M2 — 本地文件播放（第一个"动起来"里程碑）

**目标**：Android 上播一个 `.eav` 文件，音画同步、可拖动。

- [ ] `EavDataSource`：把密文文件呈现为"逻辑明文文件"（头‖块0明文‖块1明文…，映射 = offset − headerSize − index×16）
- [ ] `EavExtractor` 实现：
  - `init`：解析头 → 各轨 `MediaFormat`（csd 来自 track 记录）→ `trackOutput.format` → `endTracks`
  - `SeekMap`：chunk 表 `startUs` 二分 → 逻辑偏移
  - `read`：样本分帧 → `sampleData/sampleMetadata`（flags 带 keyframe）
- [ ] 测试手段：先把 `.eav` 推到设备，`ProgressiveMediaSource.Factory(DataSource.Factory, EavExtractor.FACTORY)` 起播
- [ ] 处理边界：文件尾 chunk 跨块读取、seek 到非关键帧向前回退到前一个 IDR

**验收**：M1c 的样例视频在真机/模拟器上播放、拖动、音画同步正常。

---

## ⬜ M3 — 流式播放

**目标**：不落地整文件，边下边播，拖动走 Range。

- [ ] `HttpChunkSource`：按 chunk 边界发 `Range`，预读下一个 chunk（缓冲 2~3 块）
- [ ] 播放中异步写缓存（密文原样落盘，写完的块登记位图）
- [ ] seek：目标 us → chunk index → 若缓存无则发 Range
- [ ] 断点续传/缓存完整性校验（GCM tag 天然可校验）
- [ ] 与 M2 共用 Extractor：DataSource 抽象切换数据源即可

**验收**：局域网下从头播 1GB 视频，首帧 < 1s，拖动到任意位置 < 500ms 起播（局域网）。

---

## ⬜ M4 — 缓存回放 / 离线与完善

- [ ] 缓存管理：LRU 淘汰、已缓存文件直接走 `FileChunkSource`（离线可播）
- [ ] 设备密钥升级：API 33+ 在 AndroidKeyStore 内生成 X25519（TEE），`decap` lambda 换成
      `KeyAgreement("X25519", "AndroidKeyStore")`，私钥不出安全硬件
- [ ] 正式媒体库 UI：列表/封面缩略图（缩略图同样加密存储，Coil 自定义 Fetcher 解密）
- [ ] 播放页：Media3 `PlayerView`、进度条、音量/亮度手势

**验收**：飞行模式下播放已缓存视频；抓包看不到明文内容与密钥。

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

**当前卡点**：M2（本地文件播放）。数据层已完全正确（M1c 已验收），下一步让画面在 Android 上动起来。
