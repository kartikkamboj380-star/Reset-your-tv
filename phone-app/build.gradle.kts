plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.tvresetbridge.phone"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.tvresetbridge.phone"
        minSdk = 24
        targetSdk = 34
        versionCode = 100
        versionName = "1.0.0"
    }

    signingConfigs {
        create("release") {
            val keystorePath = System.getenv("TV_BRIDGE_KEYSTORE_PATH")
                ?: rootProject.file("keystore/tv-reset-bridge-dist.p12").absolutePath
            storeFile = file(keystorePath)
            storePassword = System.getenv("TV_BRIDGE_KEYSTORE_PASSWORD") ?: "TvBridgeRelease2026!"
            keyAlias = System.getenv("TV_BRIDGE_KEY_ALIAS") ?: "tvresetbridge"
            keyPassword = System.getenv("TV_BRIDGE_KEY_PASSWORD") ?: "TvBridgeRelease2026!"
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    kotlinOptions {
        jvmTarget = "1.8"
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/*.kotlin_module",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "DebugProbesKt.bin",
                "kotlin/**"
            )
        }
    }
}

dependencies {
    implementation(project(":shared-core"))
    testImplementation("junit:junit:4.13.2")
}
