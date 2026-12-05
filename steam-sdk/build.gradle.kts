plugins {
    id("com.android.library")
    id("maven-publish")
}

group = System.getenv("GROUP")?.takeIf { it.isNotBlank() } ?: "io.github.depotcore"
version = System.getenv("VERSION")?.takeIf { it.isNotBlank() } ?: "0.1.0"

android {
    namespace = "io.github.depotcore.steam"
    compileSdk = 37

    defaultConfig {
        minSdk = 31
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    publishing {
        singleVariant("release") {
            withSourcesJar()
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
        )
    }
}

dependencies {
    // Steam CM / Authentication / PICS / Content / DepotManifest (MIT)
    implementation("in.dragonbra:javasteam:1.8.0")
    // JavaSteam declares protobuf-java, coroutines & okhttp at runtime scope; expose for compile classpath
    implementation("com.google.protobuf:protobuf-java:4.31.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("com.squareup.okhttp3:okhttp:5.3.2")
    // Upstream BouncyCastle JCA provider (appended after removing Android's stripped "BC")
    implementation("org.bouncycastle:bcprov-jdk18on:1.78.1")
    // Pure Java LZMA for Valve VZ chunks
    implementation("org.tukaani:xz:1.10")
    // 16 KB page-aligned native Zstd AAR (NDK r29) for Valve VSZ chunks
    implementation("com.github.luben:zstd-jni:1.5.7-16@aar")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    // Desktop JNI jar for JVM unit tests exercising Zstd chunk decompression
    testImplementation("com.github.luben:zstd-jni:1.5.7-16")
}

afterEvaluate {
    publishing {
        publications {
            create<MavenPublication>("release") {
                from(components["release"])
                groupId = project.group.toString()
                artifactId = "steam-sdk"
                version = project.version.toString()
            }
        }
    }
}
