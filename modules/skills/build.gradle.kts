plugins {
    id("korda.library")
}

kordaLibrary {
    consumerMainClass = "example.korda.skills.SkillsConsumerApp"
    integrationMainClass = "example.korda.skills.SkillsIntegrationApp"
    exportedPackages = setOf("io.github.izuloom.korda.skills")
}

dependencies {
    implementation("org.snakeyaml:snakeyaml-engine:2.10")
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}
