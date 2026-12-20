plugins {
    alias(libs.plugins.kotlin.jvm)
}

group = "dev.eav"
version = "0.1.0"

dependencies {
    // X25519 轻量级 API（JVM 与 Android 行为一致，不依赖各平台 JCA provider 差异）
    implementation(libs.bouncycastle.bcprov)

    testImplementation(libs.kotlin.test.junit)
}

tasks.test {
    useJUnit()
}
