import com.vanniktech.maven.publish.AndroidSingleVariantLibrary
import com.vanniktech.maven.publish.JavadocJar
import com.vanniktech.maven.publish.SourcesJar

plugins {
    id("com.android.library")
    id("com.vanniktech.maven.publish")
}

val publishGroup = System.getenv("GROUP")?.takeIf { it.isNotBlank() } ?: "io.github.depotcore"
val publishVersion = providers.gradleProperty("depotcore.publishVersion").orNull?.takeIf { it.isNotBlank() }
    ?: System.getenv("VERSION")?.takeIf { it.isNotBlank() }
    ?: "0.3.0-alpha.2"

group = publishGroup
version = publishVersion

android {
    namespace = "io.github.depotcore.amphora.bridge"
    compileSdk = 37

    defaultConfig {
        minSdk = 31
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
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

val amphoraPluginApiVersion = providers.gradleProperty("amphora.pluginApiVersion").getOrElse("0.3.0-alpha.2")

dependencies {
    api(project(":depotcore-core"))
    api("build.amphora:amphora-plugin-api:$amphoraPluginApiVersion")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

mavenPublishing {
    configure(
        AndroidSingleVariantLibrary(
            variant = "release",
            sourcesJar = SourcesJar.Sources(),
            javadocJar = JavadocJar.Empty(),
        ),
    )
    coordinates(publishGroup, "depotcore-amphora", publishVersion)
    pom {
        name.set("DepotCore Amphora Bridge")
        description.set(
            "Reusable Amphora Plugin Protocol v1.1 FileBroker sink, install coordinator, mappers, and UIDT transfer job bridge built on :depotcore-core.",
        )
        url.set("https://github.com/depotcore/depotcore")
        licenses {
            license {
                name.set("MIT")
                url.set("https://opensource.org/licenses/MIT")
                distribution.set("repo")
            }
        }
        developers {
            developer {
                id.set("SuperRailgun")
                name.set("SuperRailgun")
                url.set("https://github.com/depotcore")
            }
        }
        scm {
            url.set("https://github.com/depotcore/depotcore")
            connection.set("scm:git:https://github.com/depotcore/depotcore.git")
            developerConnection.set("scm:git:ssh://git@github.com/depotcore/depotcore.git")
        }
    }
    publishToMavenCentral(automaticRelease = true)
    if (providers.gradleProperty("signingInMemoryKey").isPresent) {
        signAllPublications()
    }
}
