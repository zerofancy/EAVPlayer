// EAVPlayer — 私有加密视频/音频/图片播放器（CS 架构）
// 根构建：统一通过 Version Catalog（gradle/libs.versions.toml）声明插件版本，具体配置在各子模块。
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.room) apply false
    alias(libs.plugins.shadow) apply false
}

// 所有模块统一目标字节码 17（Android AGP 要求 ≥17，JVM 侧保持一致）
subprojects {
    tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
        compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
    tasks.withType<JavaCompile>().configureEach {
        sourceCompatibility = "17"
        targetCompatibility = "17"
    }
}
