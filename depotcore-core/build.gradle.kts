plugins {
    id("com.android.library")
    id("maven-publish")
}

group = System.getenv("GROUP")?.takeIf { it.isNotBlank() } ?: "io.github.depotcore"
version = System.getenv("VERSION")?.takeIf { it.isNotBlank() } ?: "0.2.0"

android {
    namespace = "io.github.depotcore.core"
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
                artifactId = "depotcore-core"
                version = project.version.toString()
            }
        }
    }
}
