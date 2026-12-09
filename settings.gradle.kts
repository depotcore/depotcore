pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        if (providers.gradleProperty("useMavenLocal").orNull == "true") {
            mavenLocal()
        }
        google()
        mavenCentral()
        maven("https://maven.amphora.build") {
            name = "amphoraPreview"
            content {
                // Only pre-release coordinates hit R2; stable releases stay strictly on Maven Central.
                includeVersionByRegex("build\\.amphora", ".*", ".*-(alpha|beta|rc)\\.\\d+")
            }
        }
    }
}

rootProject.name = "depotcore"
include(":depotcore-core", ":depotcore-steam", ":depotcore-amphora", ":depotcore-launch-offline", ":app")
