plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.zhuyin9grid.ime"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.zhuyin9grid.ime"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        val localKeystore = rootProject.file("keystore/local-dev.jks")
        if (localKeystore.exists()) {
            create("localDev") {
                storeFile = localKeystore
                storePassword = System.getenv("ZHUYIN_KEYSTORE_PASS") ?: "zhuyin9grid-dev"
                keyAlias = System.getenv("ZHUYIN_KEY_ALIAS") ?: "zhuyin9grid-dev"
                keyPassword = System.getenv("ZHUYIN_KEY_PASS") ?: "zhuyin9grid-dev"
            }
        }
    }

    buildTypes {
        debug {
            val localDev = signingConfigs.findByName("localDev")
            if (localDev != null) {
                signingConfig = localDev
            }
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            val localDev = signingConfigs.findByName("localDev")
            if (localDev != null) {
                signingConfig = localDev
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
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
