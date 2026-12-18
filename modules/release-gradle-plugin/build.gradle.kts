plugins {
    id("korda.library")
}

kordaLibrary {
    consumerMainClass = "consumer.ReleaseGradlePluginConsumer"
    integrationMainClass = "consumer.ReleaseGradlePluginIntegration"
    nativeMainClass = "consumer.ReleaseGradlePluginNativeHost"
    exportedPackages = setOf("io.github.izuloom.korda.release.gradle")
}

gradlePlugin {
    plugins {
        create("releaseVerification") {
            id = "io.github.izuloom.korda.release-verification"
            implementationClass = "io.github.izuloom.korda.release.gradle.ReleaseVerificationPlugin"
            displayName = "Korda Release Verification Plugin"
            description = "Headless release candidate staging, isolated resolution verification, and release gate orchestration."
        }
    }
}

val functionalTest = sourceSets.create("functionalTest") {
    java.srcDir("src/functionalTest/java")
    resources.srcDir("src/functionalTest/resources")
    compileClasspath += sourceSets.main.get().output
    runtimeClasspath += output + compileClasspath
}

configurations.named("functionalTestImplementation") {
    extendsFrom(configurations.testImplementation.get())
}
configurations.named("functionalTestRuntimeOnly") {
    extendsFrom(configurations.testRuntimeOnly.get())
}

val toolchains = project.extensions.getByType(JavaToolchainService::class.java)

tasks.register<Test>("functionalTest") {
    group = "verification"
    description = "Run pre-stage Gradle TestKit and promotion control functional tests for release-gradle-plugin."
    testClassesDirs = functionalTest.output.classesDirs
    classpath = functionalTest.runtimeClasspath
    useJUnitPlatform()
    javaLauncher.set(toolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(27)) })
    systemProperty("file.encoding", "UTF-8")
    systemProperty("korda.plugin.root", projectDir.absolutePath)
    systemProperty("korda.repo.root", rootDir.absolutePath)
    systemProperty("korda.gradle.user.home", gradle.gradleUserHomeDir.absolutePath)
    providers.gradleProperty("localUpstreamRepo").orNull?.let { systemProperty("korda.upstream.repo", it) }
    providers.gradleProperty("localUpstreamInventory").orNull?.let { systemProperty("korda.upstream.inventory", it) }
    dependsOn(tasks.named("jar"), tasks.named("generatePomFileForPluginMavenPublication"),
        tasks.named("generateMetadataFileForPluginMavenPublication"),
        tasks.named("generatePomFileForReleaseVerificationPluginMarkerMavenPublication"))
}

dependencies {
    api("io.github.izuloom.korda:release-verification:0.1.0")
    implementation(libs.jackson)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)

    add("functionalTestImplementation", gradleTestKit())
}
