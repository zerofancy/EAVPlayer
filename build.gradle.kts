// EAVPlayer — 私有加密视频/音频/图片播放器（CS 架构）
// 根构建：统一声明插件版本，具体配置在各子模块。
plugins {
    id("com.android.application") version "8.13.2" apply false
    id("org.jetbrains.kotlin.jvm") version "2.2.21" apply false
    id("org.jetbrains.kotlin.android") version "2.2.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.21" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.2.21" apply false
    id("com.gradleup.shadow") version "9.1.0" apply false
}

// 所有模块统一目标字节码 17（Android AGP 8 要求 ≥17，JVM 侧保持一致）
subprojects {
    tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
        compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
    tasks.withType<JavaCompile>().configureEach {
        sourceCompatibility = "17"
        targetCompatibility = "17"
    }
}
