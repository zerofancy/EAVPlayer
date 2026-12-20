plugins {
    alias(libs.plugins.kotlin.jvm)
    application
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.shadow)
}

group = "dev.eav"
version = "0.1.0"

dependencies {
    implementation(project(":eav-core"))

    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.netty)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json.jvm)
    implementation(libs.ktor.server.status.pages)
    implementation(libs.ktor.server.call.logging)
    implementation(libs.ktor.server.cors)

    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.logback.classic)

    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.kotlin.test.junit)
}

application {
    mainClass.set("dev.eav.server.ApplicationKt")
}

// 生产部署产物：单个 fat jar（与部署目录内其他项目同惯例：<name>-all.jar）
tasks.shadowJar {
    archiveFileName.set("eavplayer-all.jar")
    manifest {
        attributes["Main-Class"] = "dev.eav.server.ApplicationKt"
    }
    mergeServiceFiles()
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")
}

tasks.test {
    useJUnit()
}
