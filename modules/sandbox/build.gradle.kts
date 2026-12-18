plugins {
    id("korda.library")
}

kordaLibrary {
    consumerMainClass = "consumer.SandboxConsumer"
    integrationMainClass = "consumer.SandboxIntegration"
    nativeMainClass = "consumer.SandboxConsumer"
    exportedPackages = setOf("io.github.izuloom.korda.sandbox")
}

dependencies {
    api("io.github.izuloom.korda:workspace:0.1.0")

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation("org.xerial:sqlite-jdbc:3.49.1.0")
    testRuntimeOnly(libs.junit.launcher)
}
