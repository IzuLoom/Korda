pluginManagement {
    includeBuild("build-logic")
    repositories {
        // Resolve the included plugin's libraries directly. Portal redirects bypass the Central mirror.
        mavenCentral { content { excludeGroupAndSubgroups("org.gradle.toolchains") } }
        gradlePluginPortal()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositories { mavenCentral() }
}

rootProject.name = "korda"
include(":mxc")
project(":mxc").projectDir = file("modules/mxc")
include(":signalr")
project(":signalr").projectDir = file("modules/signalr")
include(":signalr-spring")
project(":signalr-spring").projectDir = file("modules/signalr-spring")
include(":signalr-lab")
project(":signalr-lab").projectDir = file("tests/signalr")
