plugins {
    id("com.android.application") version "8.11.2"
    kotlin("android") version "2.2.21"
}

android {
    namespace = "com.vapk.tv"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.vapk.tv"
        minSdk = 24
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"

        ndk {
            abiFilters += listOf("armeabi-v7a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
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
}
