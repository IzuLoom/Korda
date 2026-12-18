plugins {
    id("korda.library")
}

kordaLibrary {
    consumerMainClass = "consumer.DeviceClientJdkConsumer"
    integrationMainClass = "consumer.DeviceClientJdkIntegration"
    nativeMainClass = "consumer.DeviceClientJdkConsumer"
    exportedPackages = setOf("io.github.izuloom.korda.device.jdk")
}

dependencies {
    api("io.github.izuloom.korda:device-contracts:0.1.0")
    implementation("tools.jackson.core:jackson-core:3.3.0")

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}
