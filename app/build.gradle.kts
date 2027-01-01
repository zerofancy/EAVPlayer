import com.android.build.api.variant.SigningConfigInfo
import java.security.KeyStore
import java.security.PrivateKey
import java.util.Properties
import me.okonecny.gradlekeyring.PublicKeyringExtension

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.room)
}

room {
    schemaDirectory("$projectDir/schemas")
}

// ---- Release 签名（Gradle Keyring；keystore 路径/别名在本地 local.properties，密码在系统钥匙圈）----
val localSigningProperties = Properties().apply {
    rootProject.file("local.properties").takeIf { it.isFile }?.inputStream()?.use { load(it) }
}

fun signingProperty(name: String): String? =
    providers.gradleProperty(name).orNull ?: localSigningProperties.getProperty(name)

val keyringSigningEnabled = when (val value = signingProperty("keyringSigning") ?: "true") {
    "true" -> true
    "false" -> false
    else -> throw GradleException("keyringSigning must be true or false, received '$value'.")
}

fun requiredSigningProperty(name: String): String = signingProperty(name)
    ?.takeIf { it.isNotBlank() }
    ?: throw GradleException(
        "Set $name in local.properties or with -P$name. See README「应用更新与发布」."
    )

fun signingPassword(name: String): String {
    val keyring = rootProject.extensions.getByType(PublicKeyringExtension::class.java)
    return keyring.secrets[name]?.takeUnless { it == "<not set>" || it.isEmpty() }
        ?: throw GradleException(
            "Signing secret '$name' is unavailable. Run ./scripts/init-keyring-signing.sh " +
                "or ./gradlew --no-configuration-cache -PkeyringSigning=false :setSecretValue --name=$name."
        )
}

android {
    namespace = "dev.eav.player"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        applicationId = "dev.eav.player"
        minSdk = 26
        targetSdk = 34
        versionCode = 3
        versionName = "0.2.1"
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true // android.jar 桩返回默认值（Uri 等）
    }
}

// Release 签名仅在需要时读取钥匙圈密码，不写入配置缓存。
val releaseSigningConfig = providers.provider {
    if (!keyringSigningEnabled) {
        throw GradleException("Release signing is not configured. Set keyringSigning=true to enable it.")
    }
    @Suppress("DEPRECATION")
    if (gradle.startParameter.isConfigurationCacheRequested) {
        throw GradleException("Keyring signing requires --no-configuration-cache to avoid caching passwords.")
    }
    val keystore = rootProject.file(requiredSigningProperty("keyringStoreFile"))
    if (!keystore.isFile) {
        throw GradleException("Signing keystore does not exist: $keystore")
    }
    val alias = requiredSigningProperty("keyringKeyAlias")
    SigningConfigInfo(
        storeFile = keystore,
        storePassword = signingPassword("android_store_password"),
        keyAlias = alias,
        keyPassword = signingPassword("android_key_password"),
        storeType = KeyStore.getDefaultType(),
    )
}

androidComponents {
    onVariants(selector().withBuildType("release")) { variant ->
        if (keyringSigningEnabled) {
            variant.signingConfig?.from(releaseSigningConfig)
        }
    }
}

tasks.register("verifyReleaseSigning") {
    group = "verification"
    description = "Checks the release keystore, passwords, private key and certificate chain without building."
    notCompatibleWithConfigurationCache("Reads local signing credentials")
    doLast {
        val config = releaseSigningConfig.get()
        val keystore = config.storeFile
        val alias = config.keyAlias
        val storePassword = config.storePassword.toCharArray()
        val keyPassword = config.keyPassword.toCharArray()
        try {
            val store = KeyStore.getInstance(keystore, storePassword)
            if (store.getKey(alias, keyPassword) !is PrivateKey) {
                throw GradleException("Signing alias '$alias' does not contain a private key.")
            }
            if (store.getCertificateChain(alias).isNullOrEmpty()) {
                throw GradleException("Signing alias '$alias' does not contain a certificate chain.")
            }
            logger.lifecycle("Release signing verified: keystore, private key and certificate chain are readable.")
        } finally {
            storePassword.fill('\u0000')
            keyPassword.fill('\u0000')
        }
    }
}

dependencies {
    implementation(project(":eav-core"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    // 网络层与服务端同构（Ktor client；CIO 引擎避免 okhttp 5.x 的 compileSdk 37 约束）
    implementation(libs.ktor.client.cio)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)

    // 播放内核（Media3 + 官方 Compose PlayerSurface）
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.ui.compose)

    // 加密封面加载（Coil 3 + 自定义 Fetcher）
    implementation(libs.coil.compose)

    // 应用更新（更新服务 https://zp.ntutn.top，软件内部名 eavplayer）
    implementation(libs.kmp.updater.compose)

    // 本地持久化（SQLite + Room）
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.androidx.media3.test.utils)
    testImplementation(libs.androidx.sqlite.bundled.jvm)
    testImplementation(libs.kotlinx.coroutines.core)
}
