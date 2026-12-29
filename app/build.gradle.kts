plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.lumapro.camera"
    compileSdk = 35
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "com.lumapro.camera"
        minSdk = 28
        targetSdk = 35
        versionCode = 40
        versionName = "13.9.0"

        // Phase 3 bring-up cutover flags: USE_LEGACY_GL_STILLS=false enables zero-copy AHB Vulkan 1.3 Compute
        // + zero-heap streaming JPEG by default, while keeping LegacyGlStillPipeline intact as runtime fallback
        // until Gate A/B passes on rodin (then delete legacy GL still shaders in Phase 4).
        buildConfigField("boolean", "USE_LEGACY_GL_STILLS", "false")
        buildConfigField("boolean", "USE_NATIVE_RAW_RING", "true")

        ndk {
            abiFilters += "arm64-v8a"
        }

        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=c++_static")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.1"
        }
    }

    signingConfigs {
        create("release") {
            storeFile = file("../lumapro-release.jks")
            storePassword = System.getenv("LP_STORE_PASS") ?: "LumaPro2026"
            keyAlias = "lumapro"
            keyPassword = System.getenv("LP_KEY_PASS") ?: "LumaPro2026"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.09.03")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.6")
    implementation("androidx.activity:activity-compose:1.9.2")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
