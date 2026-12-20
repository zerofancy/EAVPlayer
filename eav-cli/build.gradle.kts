plugins {
    alias(libs.plugins.kotlin.jvm)
    application
    alias(libs.plugins.kotlin.serialization)
}

group = "dev.eav"
version = "0.1.0"

dependencies {
    implementation(project(":eav-core"))
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.kotlin.test.junit)
}

application {
    mainClass.set("dev.eav.cli.MainKt")
}

tasks.test {
    useJUnit()
}
