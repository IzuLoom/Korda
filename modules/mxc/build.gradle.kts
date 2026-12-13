import org.gradle.api.publish.maven.tasks.GenerateMavenPom
import org.gradle.external.javadoc.StandardJavadocDocletOptions

plugins {
    idea
    `java-library`
    `maven-publish`
    id("korda.mxc") apply false
}

group = "io.github.izuloom.korda"
version = providers.gradleProperty("releaseVersion").getOrElse("0-SNAPSHOT")
require(version == "0-SNAPSHOT" || version.toString().matches(Regex("""(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)"""))) {
    "Expected a stable MAJOR.MINOR.PATCH release version"
}

java {
    toolchain.languageVersion = JavaLanguageVersion.of(libs.versions.java.get())
    withJavadocJar()
    withSourcesJar()
}

dependencies {
    api(libs.jackson)
    api(libs.jspecify)
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.junit.launcher)
}

val generatedSources = listOf("ffi", "schema", "runtime").map { layout.buildDirectory.dir("generated/sources/$it") }
idea.module {
    generatedSourceDirs.addAll(generatedSources.map { it.get().asFile })
}
sourceSets.main {
    java.srcDirs(generatedSources)
    for (set in listOf("runtime", "nativeImage")) {
        resources.srcDir(layout.buildDirectory.dir("generated/resources/$set"))
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release = java.toolchain.languageVersion.map { it.asInt() }
    options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror"))
}

tasks.compileJava { dependsOn("generateBindings", "generateSchema", "generateRuntime") }
tasks.processResources {
    dependsOn("generateRuntime", "generateNativeImage")
    exclude("**/.gitattributes")
}
tasks.named<Jar>("sourcesJar") {
    dependsOn("generateMxc")
    exclude("META-INF/korda-mxc/**", "META-INF/native-image/**", "**/.gitattributes")
}
tasks.javadoc {
    dependsOn("checkMethodDocs")
    dependsOn("generateMxc")
    // Publish the exported API. The source audit also checks private and test methods.
    exclude("**/internal/**")
    (options as StandardJavadocDocletOptions).apply {
        addStringOption("-patch-module", "io.github.izuloom.korda.mxc=${sourceSets.main.get().output.classesDirs.asPath}")
        encoding = "UTF-8"
        charSet = "UTF-8"
        noTimestamp(true)
        addBooleanOption("Xdoclint:all", true)
        addBooleanOption("Werror", true)
    }
}
val checkMethodDocs = tasks.register<Exec>("checkMethodDocs") {
    group = "verification"
    description = "Check all handwritten Java methods and constructors, including test fixtures."
    val audit = rootProject.file("build-logic/src/audit/java/DocumentedMethods.java")
    val sources = file("src")
    val launcher = javaToolchains.launcherFor(java.toolchain)
    inputs.file(audit)
    inputs.files(fileTree(sources) { include("**/*.java") })
    doFirst { commandLine(launcher.get().executablePath, audit, sources, audit.parentFile) }
}
tasks.check { dependsOn(checkMethodDocs) }
tasks.test {
    useJUnitPlatform()
    // Runtime loading requires the resources to come from the same JAR as the SDK classes.
    classpath = files(sourceSets.test.get().output, tasks.jar, configurations.testRuntimeClasspath)
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

publishing {
    publications {
        create<MavenPublication>("sdk") {
            from(components["java"])
            pom {
                name = "Korda MXC"
                description = "Java 25 FFM SDK for Microsoft MXC with stable and explicit Dev APIs."
                url = "https://github.com/IzuLoom/Korda"
                licenses {
                    license {
                        name = "MIT License"
                        url = "https://opensource.org/license/mit"
                        distribution = "repo"
                    }
                }
                developers {
                    developer {
                        id = "izuloom"
                        name = "IzuLoom contributors"
                        url = "https://github.com/IzuLoom"
                    }
                }
                scm {
                    connection = "scm:git:https://github.com/IzuLoom/Korda.git"
                    developerConnection = "scm:git:ssh://git@github.com/IzuLoom/Korda.git"
                    url = "https://github.com/IzuLoom/Korda"
                }
            }
        }
    }
}

// Maven consumers resolve the four tested files without Gradle-only metadata.
tasks.withType<GenerateModuleMetadata>().configureEach { enabled = false }
val sdkPom = tasks.named<GenerateMavenPom>("generatePomFileForSdkPublication")
val publicationVersion = version.toString()
tasks.jar {
    into("META-INF/maven/${project.group}/${project.name}") {
        from(sdkPom) { rename { "pom.xml" } }
    }
}
tasks.register<Sync>("stageMaven") {
    group = "publishing"
    description = "Stage the exact publication files for isolated consumers and release checks."
    into(layout.buildDirectory.dir("repository"))
    into("io/github/izuloom/korda/mxc/$publicationVersion") {
        from(tasks.jar, tasks.named("sourcesJar"), tasks.named("javadocJar"))
        from(sdkPom) { rename { "mxc-$publicationVersion.pom" } }
    }
}

apply(plugin = "korda.mxc")
