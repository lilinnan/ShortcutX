plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.lilinnan.shortcutx"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.lilinnan.shortcutx"
        minSdk = 35
        targetSdk = 35
        versionCode = 100
        versionName = "1.0.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20231013")
    compileOnly("de.robv.android.xposed:api:82")
    implementation("org.lsposed.hiddenapibypass:hiddenapibypass:6.1")
    implementation("org.mozilla:rhino:1.7.15")
    implementation("io.github.Rosemoe.sora-editor:editor:0.23.6")

    // Jetpack Compose + Official Kyant0/AndroidLiquidGlass (same core library as CoolApk)
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.fragment:fragment:1.8.5")
    implementation("androidx.viewpager2:viewpager2:1.1.0")
    implementation("androidx.compose.ui:ui:1.9.5")
    implementation("androidx.compose.foundation:foundation:1.9.5")
    implementation("androidx.compose.ui:ui-graphics:1.9.5")
    implementation("io.github.kyant0:backdrop:1.0.1")
    implementation("io.github.kyant0:capsule:2.1.1")
}
