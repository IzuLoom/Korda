plugins {
    `kotlin-dsl`
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}
kotlin.compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)

repositories {
    mavenCentral()
    gradlePluginPortal()
}

dependencies {
    implementation(localGroovy())
    implementation(libs.jackson)
    implementation(libs.jsonSchema)
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}

gradlePlugin {
    plugins {
        create("mxc") {
            id = "korda.mxc"
            implementationClass = "korda.MxcPlugin"
        }
        create("library") {
            id = "korda.library"
            implementationClass = "korda.LibraryPlugin"
        }
    }
}

tasks.test {
    useJUnitPlatform()
    System.getProperty("org.gradle.java.installations.paths")?.let {
        systemProperty("org.gradle.java.installations.paths", it)
    }
}
