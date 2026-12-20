plugins {
    kotlin("jvm")
    application
    kotlin("plugin.serialization")
}

group = "dev.eav"
version = "0.1.0"

dependencies {
    implementation(project(":eav-core"))
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")

    testImplementation(kotlin("test-junit"))
}

application {
    mainClass.set("dev.eav.cli.MainKt")
}

tasks.test {
    useJUnit()
}
