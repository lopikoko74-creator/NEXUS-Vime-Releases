plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.nexus.vime"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.nexus.vime"
        minSdk = 26
        targetSdk = 35
        // Release workflows override these with a monotonically increasing build code
        // and the next public semantic version. Debug builds retain the source defaults.
        versionCode = providers.gradleProperty("releaseVersionCode").orNull?.toIntOrNull() ?: 20
        versionName = providers.gradleProperty("releaseVersionName").orNull ?: "0.6.58-dev"
    }

    buildFeatures {
        buildConfig = true
    }

    signingConfigs {
        create("release") {
            val keystorePath = System.getenv("NEXUS_RELEASE_KEYSTORE")
            if (!keystorePath.isNullOrBlank()) {
                storeFile = file(keystorePath)
                storePassword = System.getenv("NEXUS_RELEASE_STORE_PASSWORD")
                keyAlias = System.getenv("NEXUS_RELEASE_KEY_ALIAS")
                keyPassword = System.getenv("NEXUS_RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        getByName("release") {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = false
        }
    }

    // PRoot and its loaders are executable Android ARM64 binaries packaged as
    // jniLibs. Keep extraction enabled so they live in nativeLibraryDir.
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("org.tukaani:xz:1.10")
    implementation("org.apache.commons:commons-compress:1.27.1")
    implementation("androidx.core:core-ktx:1.15.0")
    testImplementation("junit:junit:4.13.2")
}

