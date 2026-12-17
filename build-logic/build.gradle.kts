plugins {
    `kotlin-dsl`
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}
kotlin.compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)

repositories {
    mavenCentral()
    gradlePluginPortal()
}

dependencies {
    implementation(localGroovy())
    implementation(libs.jackson)
    implementation(libs.jsonSchema)
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}

gradlePlugin {
    plugins {
        create("mxc") {
            id = "korda.mxc"
            implementationClass = "korda.MxcPlugin"
        }
        create("library") {
            id = "korda.library"
            implementationClass = "korda.LibraryPlugin"
        }
    }
}

tasks.test {
    useJUnitPlatform()
    providers.environmentVariable("KORDA_BOOTSTRAP_OUT").orNull?.let {
        outputs.upToDateWhen { false }
        outputs.doNotCacheIf("Export the candidate staged by this run") { true }
    }
    System.getProperty("org.gradle.java.installations.paths")?.let {
        systemProperty("org.gradle.java.installations.paths", it)
    }
}

tasks.register<JavaExec>("verifyBootstrapHost") {
    group = "verification"
    description = "Run one external Java reader against the downloaded E4 fixture without staging it again."
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("korda.JointBootstrapIntegrationTestKt")
}
