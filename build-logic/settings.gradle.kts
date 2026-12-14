pluginManagement {
    // The included build resolves the Kotlin DSL plugin classpath before project repositories exist.
    repositories { mavenCentral(); gradlePluginPortal() }
}

rootProject.name = "build-logic"
dependencyResolutionManagement {
    versionCatalogs { create("libs") { from(files("../gradle/libs.versions.toml")) } }
}
