plugins {
    id("com.android.library")
    id("maven-publish")
}

group = System.getenv("GROUP")?.takeIf { it.isNotBlank() } ?: "io.github.depotcore"
version = System.getenv("VERSION")?.takeIf { it.isNotBlank() } ?: "0.2.0"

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
    api(project(":depotcore-core"))

    // Steam CM / Authentication / PICS / Content / DepotManifest (MIT)
    implementation("in.dragonbra:javasteam:1.8.0")
    // JavaSteam declares protobuf-java, coroutines & okhttp at runtime scope; expose for compile classpath
    implementation("com.google.protobuf:protobuf-java:4.31.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("com.squareup.okhttp3:okhttp:5.3.2")
    // Upstream BouncyCastle JCA provider (appended after removing Android's stripped "BC")
    implementation("org.bouncycastle:bcprov-jdk18on:1.78.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

afterEvaluate {
    publishing {
        publications {
            create<MavenPublication>("release") {
                from(components["release"])
                groupId = project.group.toString()
                artifactId = "depotcore-steam"
                version = project.version.toString()
            }
        }
    }
}
