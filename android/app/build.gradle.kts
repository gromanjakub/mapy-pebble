import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.mapypebble.companion"
    compileSdk = 37
    defaultConfig {
        applicationId = "com.mapypebble.companion"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
        // Optional Mapy.com REST API key baked into the APK so the map works without setup.
        // Put `mapy.apiKey=...` into android/local.properties (not in git).
        val local = Properties().apply { rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) } }
        buildConfigField("String", "MAPY_API_KEY", "\"${local.getProperty("mapy.apiKey", "")}\"")
    }
    // Release signing is read from android/keystore.properties (not in git):
    //   storeFile=/path/to/release.jks, storePassword=..., keyAlias=..., keyPassword=...
    val keystoreFile = rootProject.file("keystore.properties")
    val keystore = Properties().apply { if (keystoreFile.exists()) keystoreFile.inputStream().use { load(it) } }
    signingConfigs {
        if (keystoreFile.exists()) create("release") {
            storeFile = file(keystore.getProperty("storeFile"))
            storePassword = keystore.getProperty("storePassword")
            keyAlias = keystore.getProperty("keyAlias")
            keyPassword = keystore.getProperty("keyPassword")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            if (keystoreFile.exists()) signingConfig = signingConfigs.getByName("release")
        }
    }
    buildFeatures { buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

}

dependencies {
    implementation("io.rebble.pebblekit2:client:1.3.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    testImplementation("junit:junit:4.13.2")
}
kotlin { jvmToolchain(17) }
