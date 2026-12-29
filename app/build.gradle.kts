import java.io.File

plugins {
    id("com.android.application")
    kotlin("android")
}

val releaseKeystore = System.getenv("VAPK_RELEASE_KEYSTORE")
val releaseStorePassword = System.getenv("VAPK_RELEASE_STORE_PASSWORD")
val releaseKeyAlias = System.getenv("VAPK_RELEASE_KEY_ALIAS")
val releaseKeyPassword = System.getenv("VAPK_RELEASE_KEY_PASSWORD")
val hasReleaseSigning = !releaseKeystore.isNullOrBlank() &&
    !releaseStorePassword.isNullOrBlank() &&
    !releaseKeyAlias.isNullOrBlank() &&
    !releaseKeyPassword.isNullOrBlank() &&
    File(releaseKeystore).isFile

android {
    namespace = "com.vapk.tv"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.vapk.tv"
        minSdk = 24
        targetSdk = 35
        versionCode = 48
        versionName = "1.0.47"

        ndk {
            // TV 使用 armeabi-v7a；手机 / 卓易通为 64 位环境，需要 arm64-v8a。
            abiFilters += listOf("armeabi-v7a", "arm64-v8a")
        }
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = File(releaseKeystore!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
                // 卓易通等兼容层安装器按 META-INF/*.RSA/*.SF 查找证书；只带 v2/v3 会被报
                // “未包含任何证书”。显式同时启用 v1 + v2/v3，兼容旧安装器和现代 Android。
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (hasReleaseSigning) signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation(project(":core"))
    implementation(files("libs/libv2ray.aar"))
    implementation("io.grpc:grpc-okhttp:1.63.0")
    implementation("io.grpc:grpc-stub:1.63.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
