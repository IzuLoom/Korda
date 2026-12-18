plugins {
    id("korda.library")
}

kordaLibrary {
    consumerMainClass = "consumer.McpDeviceConsumer"
    integrationMainClass = "consumer.McpDeviceIntegration"
    nativeMainClass = "consumer.McpDeviceConsumer"
    exportedPackages = setOf("io.github.izuloom.korda.mcp.device")
}

dependencies {
    api("io.github.izuloom.korda:mcp-core:0.1.0")
    api("io.github.izuloom.korda:device-contracts:0.1.0")
    implementation("tools.jackson.core:jackson-core:3.2.1")

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}
