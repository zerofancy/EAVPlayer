# AGENTS.md — EAVPlayer 项目开发约定

## 项目概览
EAVPlayer 是单用户私有云加密媒体播放器（CS 架构），包含 4 个 Gradle 模块：
- `eav-core`：JVM / Android 共用核心库（HPKE / AES-256-GCM / EAV 容器格式 / MP4 remux）
- `eav-cli`：离线 CLI 工具（`keygen` / `encrypt` / `inspect`）
- `server`：Ktor 服务端（认证、公钥注册、会话式上传、媒体库、header/key/data Range 分发）
- `app`：Android 客户端（设备密钥管理、API 客户端、Media3 + 自定义 `EavDataSource` / `EavExtractor` 播放管线）

## Android 客户端 UI 技术规范（强制）
1. **纯 Jetpack Compose**：
   - 应用界面统一使用 **Jetpack Compose + Material 3** 实现；
   - **禁止使用基于 Android View 的界面**（包括 XML layout 以及命令式 `LinearLayout` / `ScrollView` / `Button` / `EditText` / `TextView` / `PlayerView` 等传统 View 控件）。
   - 视频画面渲染优先使用 Media3 官方 Compose 组件（`androidx.media3:media3-ui-compose` 的 `PlayerSurface`），播放控制栏（播放/暂停、进度条拖动、时间显示、返回等）均用 Compose 实现。
2. **单 Activity 架构（Single-Activity）**：
   - 全应用仅保留唯一 `MainActivity`（继承 `ComponentActivity`），通过 `setContent { ... }` 承载所有页面与路由状态；
   - **禁止新增第二个 Activity**（如独立的 `PlayerActivity`、`SettingsActivity` 等）；
   - 页面导航、返回键拦截（`BackHandler`）、播放页屏幕方向与系统栏控制均在单 Activity 内的 Compose 导航与生命周期副作用（`DisposableEffect` / `LaunchedEffect`）中完成。

## 工程与协作约束
- **统一工具链**：Gradle wrapper (`./gradlew`，Gradle 9.6.0) + AGP 9.5.3（内置 Kotlin + 新 DSL）+ Kotlin 2.5.0 + Compose Compiler Gradle Plugin (`org.jetbrains.kotlin.plugin.compose`) + Version Catalog (`gradle/libs.versions.toml`) + JVM target 17。依赖与外部插件统一在 `gradle/libs.versions.toml` 中管理，禁止在模块 `build.gradle.kts` 中硬编码版本坐标。
- **规格与测试同步**：任何涉及 EAV 容器格式、样本分帧、密码学（HPKE / nonce / AAD / MAC）的变更，必须同步更新 `docs/EAV-SPEC-v0.md` 与对应单元测试。
- **验收基线**：改动提交前运行 `./gradlew :eav-core:test :eav-cli:build :server:test :app:testDebugUnitTest :app:assembleDebug`，确保测试全绿、APK 可正常打包。
- **服务端部署**：生产部署配置见 `docs/DEPLOY.md`，除非明确要求，不要修改本机 `eavplayer.service` 部署状态。
- **应用更新发布**：Android 更新服务为 `https://zp.ntutn.top`（软件内部名 `eavplayer`）；版本号在 `app/build.gradle.kts`，发布说明在 `CHANGELOG.md`，发布用 `scripts/publish_release.py`（默认发布 release APK）。Release 签名走 Gradle Keyring：keystore 路径/别名放本地 `local.properties`（`keyringStoreFile` / `keyringKeyAlias`，本机为 `~/.android/keystores/ntutn.top`、别名 `key0`），密码存系统钥匙圈（`scripts/init-keyring-signing.sh` 初始化）；构建用 `./gradlew --no-configuration-cache :app:assembleRelease`。发布 Token 只放环境变量 `PUBLISH_TOKEN` 或被忽略的 `local.properties`（`app.updatePublishToken`）；禁止入库或打印。
- **进度文档**：里程碑进度与验收记录维护在 `docs/MILESTONES.md`。
