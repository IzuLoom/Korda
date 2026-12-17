plugins {
    id("korda.library")
}

kordaLibrary {
    consumerMainClass = "consumer.McpCoreConsumer"
    integrationMainClass = "consumer.McpCoreIntegration"
    nativeMainClass = "consumer.McpCoreConsumer"
    exportedPackages = setOf("io.github.izuloom.korda.mcp")
}

dependencies {
    implementation("tools.jackson.core:jackson-core:3.2.1")
    implementation("tools.jackson.core:jackson-databind:3.2.1")
    implementation("tools.jackson.dataformat:jackson-dataformat-yaml:3.2.1")
    implementation("com.fasterxml.jackson.core:jackson-annotations:2.22")
    implementation("com.networknt:json-schema-validator:3.0.8") {
        // Align SLF4J with the direct 2.0.20 pin so strict failOnVersionConflict consumers resolve cleanly.
        exclude(group = "org.slf4j", module = "slf4j-api")
    }
    implementation("org.slf4j:slf4j-api:2.0.20")

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}
