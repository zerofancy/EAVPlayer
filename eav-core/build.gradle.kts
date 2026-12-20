plugins {
    kotlin("jvm")
}

group = "dev.eav"
version = "0.1.0"

dependencies {
    // X25519 轻量级 API（JVM 与 Android 行为一致，不依赖各平台 JCA provider 差异）
    implementation("org.bouncycastle:bcprov-jdk18on:1.80.2")

    testImplementation(kotlin("test-junit"))
}

tasks.test {
    useJUnit()
}
