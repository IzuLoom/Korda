plugins {
    id("korda.library")
}

kordaLibrary {
    consumerMainClass = "consumer.DeviceSpringStarterConsumer"
    integrationMainClass = "consumer.DeviceSpringStarterIntegration"
    nativeMainClass = "consumer.DeviceSpringStarterNativeConsumer"
    nativeDisabledMainClass = "consumer.DeviceSpringStarterNativeDisabledConsumer"
    exportedPackages = setOf("io.github.izuloom.korda.device.spring")
}

dependencies {
    api("io.github.izuloom.korda:device-contracts:0.1.0")
    api("org.springframework.boot:spring-boot-starter-websocket:4.2.0") {
        // Align SLF4J/JSpecify versions and omit optional OSGi/BND/ErrorProne compile-only
        // annotations pulled via log4j-api so Maven and Gradle consumers have exact parity.
        exclude(group = "org.slf4j", module = "slf4j-api")
        exclude(group = "org.jspecify", module = "jspecify")
        exclude(group = "biz.aQute.bnd", module = "biz.aQute.bnd.annotation")
        exclude(group = "com.google.errorprone", module = "error_prone_annotations")
        exclude(group = "org.osgi", module = "org.osgi.annotation.bundle")
        exclude(group = "org.osgi", module = "org.osgi.annotation.versioning")
        exclude(group = "org.osgi", module = "org.osgi.resource")
        exclude(group = "org.osgi", module = "org.osgi.service.serviceloader")
    }
    api("org.slf4j:slf4j-api:2.0.20")
    api("org.jspecify:jspecify:1.0.1")

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}
