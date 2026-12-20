plugins {
    kotlin("jvm")
    application
    kotlin("plugin.serialization")
    id("com.gradleup.shadow")
}

group = "dev.eav"
version = "0.1.0"

val ktorVersion = "3.6.0"

dependencies {
    implementation(project(":eav-core"))

    implementation("io.ktor:ktor-server-core-jvm:$ktorVersion")
    implementation("io.ktor:ktor-server-netty-jvm:$ktorVersion")
    implementation("io.ktor:ktor-server-content-negotiation-jvm:$ktorVersion")
    implementation("io.ktor:ktor-serialization-kotlinx-json-jvm:$ktorVersion")
    implementation("io.ktor:ktor-server-status-pages-jvm:$ktorVersion")
    implementation("io.ktor:ktor-server-call-logging-jvm:$ktorVersion")
    implementation("io.ktor:ktor-server-cors-jvm:$ktorVersion")

    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("ch.qos.logback:logback-classic:1.5.18")

    testImplementation("io.ktor:ktor-server-test-host-jvm:$ktorVersion")
    testImplementation(kotlin("test-junit"))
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
