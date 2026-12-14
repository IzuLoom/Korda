pluginManagement {
    repositories {
        mavenCentral {
            // Only the Plugin Portal hosts these modules. Keep Central first for Kotlin dependencies.
            content {
                excludeModule("org.gradle.kotlin.kotlin-dsl", "org.gradle.kotlin.kotlin-dsl.gradle.plugin")
                excludeModule("org.gradle.kotlin", "gradle-kotlin-dsl-plugins")
            }
        }
        gradlePluginPortal()
    }
}

rootProject.name = "build-logic"
dependencyResolutionManagement {
    versionCatalogs { create("libs") { from(files("../gradle/libs.versions.toml")) } }
}
