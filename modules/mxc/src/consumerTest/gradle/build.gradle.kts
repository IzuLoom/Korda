import java.security.MessageDigest
import java.util.HexFormat

plugins {
    java
}

val candidateVersion = providers.gradleProperty("candidateVersion").get()
val candidateSha256 = providers.gradleProperty("candidateSha256").get()
val candidateRepository = file(providers.gradleProperty("consumerRepo").get())

repositories {
    exclusiveContent {
        forRepository {
            maven {
                url = uri(candidateRepository)
                metadataSources {
                    mavenPom()
                    ignoreGradleMetadataRedirection()
                }
            }
        }
        filter { includeModule("io.github.izuloom.korda", "mxc") }
    }
    mavenCentral()
}

dependencies {
    implementation("io.github.izuloom.korda:mxc:$candidateVersion")
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(providers.gradleProperty("javaRelease").map(String::toInt))
    options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror"))
}

tasks.register("verifyResolvedSdk") {
    dependsOn(tasks.classes)
    doLast {
        val jar = configurations.runtimeClasspath.get().resolve().single { it.name == "mxc-$candidateVersion.jar" }
        check(jar.canonicalFile.toPath().startsWith(candidateRepository.canonicalFile.toPath()))
        val actual = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(jar.readBytes()))
        check(actual == candidateSha256) { "Independent Gradle consumer selected a different SDK" }
    }
}

tasks.register<JavaExec>("runGradleConsumer") {
    dependsOn("verifyResolvedSdk")
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass = "consumer.ValueSmoke"
    enableAssertions = true
}
