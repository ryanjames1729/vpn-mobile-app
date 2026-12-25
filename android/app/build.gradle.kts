plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// Version comes from the release workflow (-PhsVersionName / -PhsVersionCode).
// Local and CI test builds use the defaults.
val hsVersionName = providers.gradleProperty("hsVersionName").orNull ?: "0.0.0-dev"
val hsVersionCode = providers.gradleProperty("hsVersionCode").orNull?.toInt() ?: 1

// Release signing is configured only when the release workflow provides a
// keystore. Without it, assembleRelease produces an unsigned APK, which is
// what CI uses for its checks. The keystore never lives in the repository.
val keystoreFile = providers.environmentVariable("HS_KEYSTORE_FILE").orNull
val keystorePassword = providers.environmentVariable("HS_KEYSTORE_PASSWORD").orNull

android {
    namespace = "dev.homeshield.app"
    // Compile against Android 17 QPR2 (API 37.2): the Compose libraries need
    // it. targetSdk stays at 37, which is what decides runtime behavior.
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "dev.homeshield.app"
        minSdk = 34
        targetSdk = 37
        versionCode = hsVersionCode
        versionName = hsVersionName
    }

    signingConfigs {
        if (keystoreFile != null && keystorePassword != null) {
            create("release") {
                storeFile = file(keystoreFile)
                storePassword = keystorePassword
                keyAlias = "homeshield"
                keyPassword = keystorePassword
                // v3 allows the signing key to be rotated later without
                // uninstalling the app.
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        debug {
            // Lets a debug build sit next to the signed release on one phone.
            applicationIdSuffix = ".debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
        // The release build plus the Local Network permission (src/smoke), for the
        // emulator test only. It is never released: the release workflow builds "release".
        create("smoke") {
            initWith(getByName("release"))
            matchingFallbacks += "release"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    lint {
        abortOnError = true
        checkReleaseBuilds = true
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.work.runtime)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit)
}
