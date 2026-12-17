plugins {
    id("com.android.application")
}

android {
    namespace = "io.github.depotcore.amphora"
    compileSdk = 37

    defaultConfig {
        applicationId = "io.github.depotcore.amphora"
        minSdk = 31
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"

        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    androidResources {
        localeFilters += setOf("en", "zh-rCN")
    }

    packaging {
        dex {
            // Compress DEX inside APK to cut download size without risky reflection stripping.
            useLegacyPackaging = true
        }
        resources {
            excludes += setOf(
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
                "META-INF/DEPENDENCIES",
                "META-INF/INDEX.LIST",
                "META-INF/io.netty.versions.properties",
                "META-INF/*.kotlin_module",
                "META-INF/androidx/**",
                "org/bouncycastle/pqc/**",
                "org/bouncycastle/x509/**",
                "**/*.proto",
                "DebugProbesKt.bin",
            )
        }
    }

    val releaseKsPath = System.getenv("DEPOTCORE_KEYSTORE_PATH")
    val releaseKsPass = System.getenv("DEPOTCORE_KEYSTORE_PASSWORD")
    val releaseKeyAlias = System.getenv("DEPOTCORE_KEY_ALIAS")
    val releaseKeyPass = System.getenv("DEPOTCORE_KEY_PASSWORD")
    val hasReleaseSigning =
        !releaseKsPath.isNullOrBlank() &&
            file(releaseKsPath).isFile &&
            !releaseKsPass.isNullOrBlank() &&
            !releaseKeyAlias.isNullOrBlank() &&
            !releaseKeyPass.isNullOrBlank()
    val requireReleaseSigning =
        providers.gradleProperty("amphora.requireReleaseSigning").orNull == "true"
    if (requireReleaseSigning && !hasReleaseSigning) {
        error(
            "amphora.requireReleaseSigning=true requires DEPOTCORE_KEYSTORE_PATH (existing file), " +
                "DEPOTCORE_KEYSTORE_PASSWORD, DEPOTCORE_KEY_ALIAS, and DEPOTCORE_KEY_PASSWORD.",
        )
    }

    signingConfigs {
        // Committed public-credential debug keystore so debug builds share one signature across machines.
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseKsPath!!)
                storePassword = releaseKsPass
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPass
            }
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    lint {
        warningsAsErrors = true
        abortOnError = true
        ignoreTestSources = true
        disable += setOf(
            "NewerVersionAvailable",
            "GradleDependency",
            "AndroidGradlePluginVersion",
            "ChromeOsAbiSupport",
        )
    }
}

dependencies {
    implementation(project(":depotcore-steam"))
    implementation(project(":depotcore-amphora"))
    implementation(project(":depotcore-launch-offline"))
    // Lightweight QR matrix generator for Steam QR login UI
    implementation("com.google.zxing:core:3.5.3")
    // Central-Directory zip reader for Valve's 20-byte-prefixed bins_win32.zip (:app only)
    implementation("org.apache.commons:commons-compress:1.27.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
