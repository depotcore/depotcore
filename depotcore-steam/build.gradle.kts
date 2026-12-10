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

mavenPublishing {
    configure(
        AndroidSingleVariantLibrary(
            variant = "release",
            sourcesJar = SourcesJar.Sources(),
            javadocJar = JavadocJar.Empty(),
        ),
    )
    coordinates(publishGroup, "depotcore-steam", publishVersion)
    pom {
        name.set("DepotCore Steam")
        description.set("Steam CM, PICS catalog, authentication, and CDN depot source layer built on :depotcore-core.")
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
