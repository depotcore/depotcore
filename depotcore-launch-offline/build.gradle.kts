plugins {
    id("com.android.library")
    id("maven-publish")
}

val publishGroup = System.getenv("GROUP")?.takeIf { it.isNotBlank() } ?: "io.github.depotcore"
val publishVersion = providers.gradleProperty("depotcore.publishVersion").orNull?.takeIf { it.isNotBlank() }
    ?: System.getenv("VERSION")?.takeIf { it.isNotBlank() }
    ?: "0.3.0-alpha.1"

group = publishGroup
version = publishVersion

android {
    namespace = "io.github.depotcore.launch.offline"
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

val amphoraPluginApiVersion = providers.gradleProperty("amphora.pluginApiVersion").getOrElse("0.3.0-alpha.1")

dependencies {
    api(project(":depotcore-core"))
    api("build.amphora:amphora-plugin-api:$amphoraPluginApiVersion")
    // On-device 7z extraction for the optional offline ColdClientLoader runtime pack.
    implementation("org.apache.commons:commons-compress:1.27.1")
    implementation("org.tukaani:xz:1.10")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

// Intentionally uses standard maven-publish (publishToMavenLocal / private repos only),
// NOT Maven Central publishing.
publishing {
    publications {
        register<MavenPublication>("release") {
            groupId = publishGroup
            artifactId = "depotcore-launch-offline"
            version = publishVersion
            afterEvaluate {
                from(components["release"])
            }
        }
    }
}
