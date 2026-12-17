plugins {
    id("korda.library")
}

kordaLibrary {
    consumerMainClass = "example.korda.harness.HarnessApiConsumerApp"
    integrationMainClass = "example.korda.harness.HarnessApiIntegrationApp"
    nativeMainClass = "example.korda.harness.HarnessApiConsumerApp"
    exportedPackages = setOf(
        "io.github.izuloom.korda.harness",
        "io.github.izuloom.korda.harness.usage",
    )
}

dependencies {
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}
