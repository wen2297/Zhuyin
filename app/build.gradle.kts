import java.util.Base64
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Signing credentials and version overrides come from environment variables
// (CI secrets) or the git-ignored local.properties. Never hard-code passwords
// in this file: the repository is public.
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

fun configValue(envName: String, propName: String): String? =
    System.getenv(envName)?.takeIf { it.isNotBlank() }
        ?: localProps.getProperty(propName)?.takeIf { it.isNotBlank() }

// versionCode must increase monotonically for Android upgrades. Default:
// 1000 + git commit count (CI checks out with fetch-depth: 0). Override with
// ZHUYIN_VERSION_CODE / version.code in local.properties when needed.
val gitCommitCount: Int = try {
    val proc = ProcessBuilder("git", "rev-list", "--count", "HEAD")
        .directory(rootProject.projectDir)
        .redirectErrorStream(true)
        .start()
    val out = proc.inputStream.bufferedReader().readText().trim()
    if (proc.waitFor() == 0) out.toIntOrNull() ?: 0 else 0
} catch (e: Exception) {
    0
}
val resolvedVersionCode: Int =
    configValue("ZHUYIN_VERSION_CODE", "version.code")?.toIntOrNull()
        ?: (1000 + gitCommitCount)
val resolvedVersionName: String =
    configValue("ZHUYIN_VERSION_NAME", "version.name")
        ?: "1.0.$gitCommitCount"

android {
    namespace = "com.zhuyin9grid.ime"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.zhuyin9grid.ime"
        minSdk = 26
        targetSdk = 35
        versionCode = resolvedVersionCode
        versionName = resolvedVersionName

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        val ciKeystoreB64 = System.getenv("SIGNING_KEYSTORE_BASE64")?.trim()?.takeIf { it.isNotEmpty() }
        val ciStorePass = System.getenv("SIGNING_STORE_PASSWORD")?.takeIf { it.isNotBlank() }
        val ciKeyAlias = System.getenv("SIGNING_KEY_ALIAS")?.takeIf { it.isNotBlank() }
        val ciKeyPass = System.getenv("SIGNING_KEY_PASSWORD")?.takeIf { it.isNotBlank() }

        if (ciKeystoreB64 != null && ciStorePass != null && ciKeyAlias != null && ciKeyPass != null) {
            val decodedKeystore = layout.buildDirectory.file("signing/ci-release.jks").get().asFile
            decodedKeystore.parentFile?.mkdirs()
            decodedKeystore.writeBytes(Base64.getMimeDecoder().decode(ciKeystoreB64))
            create("release") {
                storeFile = decodedKeystore
                storePassword = ciStorePass
                keyAlias = ciKeyAlias
                keyPassword = ciKeyPass
            }
        } else {
            val keystorePath = configValue("ZHUYIN_KEYSTORE_PATH", "keystore.path")
                ?: "keystore/local-dev.jks"
            val localKeystore = rootProject.file(keystorePath)
            if (localKeystore.exists()) {
                val storePass = configValue("ZHUYIN_KEYSTORE_PASS", "keystore.password")
                val alias = configValue("ZHUYIN_KEY_ALIAS", "keystore.alias")
                val keyPass = configValue("ZHUYIN_KEY_PASS", "keystore.keyPassword")
                if (storePass == null || alias == null || keyPass == null) {
                    throw GradleException(
                        "Keystore found at $keystorePath but signing credentials are missing. " +
                            "Set ZHUYIN_KEYSTORE_PASS / ZHUYIN_KEY_ALIAS / ZHUYIN_KEY_PASS " +
                            "environment variables, or keystore.password / keystore.alias / " +
                            "keystore.keyPassword in local.properties. " +
                            "Passwords must never be hard-coded in build.gradle.kts."
                    )
                }
                create("localDev") {
                    storeFile = localKeystore
                    storePassword = storePass
                    keyAlias = alias
                    keyPassword = keyPass
                }
            } else {
                logger.warn(
                    "INFO: SIGNING_KEYSTORE_BASE64 / local keystore not configured; " +
                        "release build will gracefully fall back to debug signingConfig " +
                        "while keeping full R8 optimization and resource shrinking enabled."
                )
            }
        }
    }

    buildTypes {
        debug {
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            val localDev = signingConfigs.findByName("localDev")
            if (localDev != null) {
                signingConfig = localDev
            }
        }
        release {
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.findByName("release")
                ?: signingConfigs.findByName("localDev")
                ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    androidResources {
        noCompress += listOf("db")
    }

    lint {
        abortOnError = true
        warningsAsErrors = false
        checkReleaseBuilds = false
    }

    testOptions {
        unitTests.all {
            it.maxHeapSize = "1536m"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.google.mlkit:translate:17.0.3")

    testImplementation("junit:junit:4.13.2")
}
