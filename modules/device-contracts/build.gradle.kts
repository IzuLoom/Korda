plugins {
    id("korda.library")
}

kordaLibrary {
    consumerMainClass = "consumer.DeviceContractsConsumer"
    integrationMainClass = "consumer.DeviceContractsIntegration"
    nativeMainClass = "consumer.DeviceContractsConsumer"
    exportedPackages = setOf("io.github.izuloom.korda.device")
}

dependencies {
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}
