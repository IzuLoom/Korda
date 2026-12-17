plugins {
    id("korda.library")
}

kordaLibrary {
    consumerMainClass = "consumer.WorkspaceConsumer"
    integrationMainClass = "consumer.WorkspaceIntegration"
    nativeMainClass = "consumer.WorkspaceConsumer"
    exportedPackages = setOf("io.github.izuloom.korda.workspace")
}

dependencies {
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}
