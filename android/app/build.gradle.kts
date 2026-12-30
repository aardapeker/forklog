plugins {
    id("com.android.application")
}

val runNumber = (System.getenv("VERSION_CODE") ?: "1").toInt()
// Release key from CI secrets (see README); without it the build falls back to the debug key.
val keystore = System.getenv("FORKLOG_KEYSTORE")?.let { file(it) }?.takeIf { it.exists() }

android {
    namespace = "com.aardapeker.forklog"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.aardapeker.forklog"
        minSdk = 30 // Android 11: All files access + MediaStore relative paths
        targetSdk = 36
        versionCode = runNumber
        versionName = System.getenv("VERSION") ?: "0.2.dev"
    }

    signingConfigs {
        if (keystore != null) {
            create("release") {
                storeFile = keystore
                storePassword = System.getenv("FORKLOG_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("FORKLOG_KEY_ALIAS")
                keyPassword = System.getenv("FORKLOG_KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.activity:activity-ktx:1.10.1")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0") // QR scanner, no Google Play services
    testImplementation("junit:junit:4.13.2")
}
