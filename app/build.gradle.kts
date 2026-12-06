plugins {
    id("com.android.application")
}

android {
    namespace = "com.dnslock.monitor"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.dnslock.monitor"
        minSdk = 30
        targetSdk = 34
        versionCode = 1
        versionName = "1.0-test"
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    androidResources {
        noCompress += "tflite"
    }

    // Uses the permanent key when CI provides it; otherwise the normal debug key.
    signingConfigs {
        create("fixed") {
            val path = System.getenv("KEYSTORE_PATH")
            if (path != null && file(path).exists()) {
                storeFile = file(path)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        getByName("debug") {
            if (System.getenv("KEYSTORE_PATH") != null) {
                signingConfig = signingConfigs.getByName("fixed")
            }
        }
    }
}

dependencies {
    implementation("org.tensorflow:tensorflow-lite:2.17.0")
}
