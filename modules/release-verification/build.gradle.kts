plugins {
    id("korda.library")
}

kordaLibrary {
    consumerMainClass = "consumer.ReleaseVerificationConsumer"
    integrationMainClass = "consumer.ReleaseVerificationIntegration"
    nativeMainClass = "consumer.ReleaseVerificationConsumer"
    exportedPackages = setOf("io.github.izuloom.korda.release")
}

dependencies {
    implementation(libs.jackson)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}
