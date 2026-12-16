import java.io.File

plugins {
    id("org.jetbrains.kotlin.jvm") version "2.5.0"
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}

dependencies {
    implementation(libs.jackson)
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}

tasks.test {
    useJUnitPlatform()
}

tasks.register("writeClasspath") {
    dependsOn(tasks.named("jar"))
    val output = layout.buildDirectory.file("runtime-classpath.txt")
    val runtime = configurations.named("runtimeClasspath")
    val jarFile = tasks.named<Jar>("jar").flatMap { it.archiveFile }
    outputs.file(output)
    doLast {
        val entries = listOf(jarFile.get().asFile.absolutePath) +
            runtime.get().files.map { it.absolutePath }.sorted()
        output.get().asFile.apply {
            parentFile.mkdirs()
            writeText(entries.joinToString(File.pathSeparator))
        }
    }
}
