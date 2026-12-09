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

    signingConfigs {
        val ksPath = System.getenv("DEPOTCORE_KEYSTORE_PATH")
        if (!ksPath.isNullOrBlank() && file(ksPath).isFile) {
            create("release") {
                storeFile = file(ksPath)
                storePassword = System.getenv("DEPOTCORE_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("DEPOTCORE_KEY_ALIAS")
                keyPassword = System.getenv("DEPOTCORE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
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

val amphoraPluginApiVersion = providers.gradleProperty("amphora.pluginApiVersion").getOrElse("0.3.0-alpha.1")

dependencies {
    implementation(project(":depotcore-steam"))
    implementation("build.amphora:amphora-plugin-api:$amphoraPluginApiVersion")
    // Lightweight QR matrix generator for Steam QR login UI
    implementation("com.google.zxing:core:3.5.3")
    // On-device 7z extraction for the optional offline ColdClientLoader runtime pack (:app only)
    implementation("org.apache.commons:commons-compress:1.27.1")
    implementation("org.tukaani:xz:1.10")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
