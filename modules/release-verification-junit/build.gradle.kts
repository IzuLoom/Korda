plugins {
    id("korda.library")
}

kordaLibrary {
    consumerMainClass = "consumer.ReleaseVerificationJunitConsumer"
    integrationMainClass = "consumer.ReleaseVerificationJunitIntegration"
    nativeMainClass = "consumer.ReleaseVerificationJunitNativeConsumer"
    nativeNegativeMainClass = "consumer.ReleaseVerificationJunitNegativeNativeConsumer"
    exportedPackages = setOf("io.github.izuloom.korda.release.junit")
}

dependencies {
    api("io.github.izuloom.korda:release-verification:0.1.0")
    api("org.junit.jupiter:junit-jupiter-api:6.1.3")
    api("org.junit.platform:junit-platform-launcher:6.1.3")
    implementation(libs.jackson)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform {
        excludeTags("release", "fixture-ordinary")
    }
}
