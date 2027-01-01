plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "dev.oneunlock.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.oneunlock.app"
        minSdk = 24
        targetSdk = 36
        versionCode = 19
        versionName = "1.3.10"
        vectorDrawables { useSupportLibrary = true }
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("debug")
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

    androidResources {
        localeFilters += listOf("en", "ro", "ru", "es", "fr", "de", "pt", "zh-rCN")
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/*.kotlin_module"
            )
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation(libs.oneui.design)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.xz)

    testImplementation(libs.junit)
    testImplementation(libs.json)
}
