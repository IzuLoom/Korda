plugins {
    id("korda.library")
}

kordaLibrary {
    consumerMainClass = "consumer.ExecutionApiConsumer"
    integrationMainClass = "consumer.ExecutionApiIntegration"
    nativeMainClass = "consumer.ExecutionApiConsumer"
    exportedPackages = setOf("io.github.izuloom.korda.execution")
}

dependencies {
    api("io.github.izuloom.korda:workspace:0.1.0")
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}
