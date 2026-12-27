plugins {
    id("com.android.application")
}

android {
    namespace = "com.shortcutx"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.shortcutx"
        minSdk = 28
        targetSdk = 35
        versionCode = 23
        versionName = "0.23.0"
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
}

dependencies {
    compileOnly("de.robv.android.xposed:api:82")
    implementation("org.mozilla:rhino:1.7.15")
    implementation("com.github.Dimezis:BlurView:version-3.2.0")
    implementation("io.github.Rosemoe.sora-editor:editor:0.23.6")
}
