plugins {
    id("korda.library")
}

kordaLibrary {
    consumerMainClass = "consumer.McpServerConsumer"
    integrationMainClass = "consumer.McpServerIntegration"
    nativeMainClass = "consumer.McpServerConsumer"
    exportedPackages = setOf("io.github.izuloom.korda.mcp.server")
}

dependencies {
    api("io.github.izuloom.korda:mcp-core:0.1.0")
    implementation("io.modelcontextprotocol.sdk:mcp:2.2.1") {
        // Align Jackson 3.2.1/2.22 and SLF4J 2.0.20 with direct pins so strict failOnVersionConflict consumers resolve cleanly.
        exclude(group = "tools.jackson.core", module = "jackson-databind")
        exclude(group = "com.fasterxml.jackson.core", module = "jackson-annotations")
        exclude(group = "org.slf4j", module = "slf4j-api")
    }
    implementation("tools.jackson.core:jackson-core:3.2.1")
    implementation("tools.jackson.core:jackson-databind:3.2.1")
    implementation("tools.jackson.dataformat:jackson-dataformat-yaml:3.2.1")
    implementation("com.fasterxml.jackson.core:jackson-annotations:2.22")
    implementation("org.slf4j:slf4j-api:2.0.20")
    compileOnly("jakarta.servlet:jakarta.servlet-api:6.1.0")

    testImplementation("jakarta.servlet:jakarta.servlet-api:6.1.0")
    testImplementation("org.apache.tomcat.embed:tomcat-embed-core:11.0.30")
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}
