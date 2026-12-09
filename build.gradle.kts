plugins {
    id("com.android.application") version "9.4.0" apply false
    id("com.android.library") version "9.4.0" apply false
    id("com.diffplug.spotless") version "8.0.0"
    id("com.vanniktech.maven.publish") version "0.37.0" apply false
}

spotless {
    kotlin {
        target(
            "depotcore-core/src/**/*.kt",
            "depotcore-steam/src/**/*.kt",
            "depotcore-amphora/src/**/*.kt",
            "depotcore-launch-offline/src/**/*.kt",
            "app/src/**/*.kt",
        )
        ktlint("1.7.1").editorConfigOverride(
            mapOf(
                "ktlint_code_style" to "intellij_idea",
                "max_line_length" to "120",
            ),
        )
    }
    kotlinGradle {
        target(
            "*.gradle.kts",
            "depotcore-core/*.gradle.kts",
            "depotcore-steam/*.gradle.kts",
            "depotcore-amphora/*.gradle.kts",
            "depotcore-launch-offline/*.gradle.kts",
            "app/*.gradle.kts",
        )
        ktlint("1.7.1").editorConfigOverride(
            mapOf(
                "ktlint_code_style" to "intellij_idea",
                "max_line_length" to "120",
            ),
        )
    }
}
