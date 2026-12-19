import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

plugins {
    java
}

val feature = 27
val srRepo = providers.gradleProperty("srRepo").orNull?.takeIf { it.isNotBlank() }
    ?: throw GradleException("Missing required -PsrRepo=<file://.../repo> pointing to the sealed qualification repository")
val srVersion = providers.gradleProperty("srVersion").orNull?.takeIf { it.isNotBlank() }
    ?: throw GradleException("Missing required -PsrVersion=0.1.0-sr.<40-hex> matching the sealed manifest")
val srCentralMirror = providers.gradleProperty("srCentralMirror").orNull?.takeIf { it.isNotBlank() }
val srExpectedJava = providers.gradleProperty("srExpectedJava").orNull?.takeIf { it.isNotBlank() }

require(srRepo.startsWith("file:")) { "Sealed Korda repository -PsrRepo must use file:// scheme, got: $srRepo" }

group = "io.github.izuloom.korda.lab"
version = "0-SNAPSHOT"

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(feature))
}

repositories {
    exclusiveContent {
        forRepository {
            maven {
                name = "sealedKorda"
                url = uri(srRepo)
            }
        }
        filter {
            includeGroup("io.github.izuloom.korda")
        }
    }
    if (srCentralMirror != null) {
        maven {
            name = "labCentralMirror"
            url = uri(srCentralMirror)
            isAllowInsecureProtocol = srCentralMirror.startsWith("http://127.0.0.1:") || srCentralMirror.startsWith("http://localhost:")
        }
    } else {
        mavenCentral()
    }
}

val securedRuntime = configurations.create("securedRuntime") {
    isCanBeConsumed = false
    isCanBeResolved = false
}

val securedRuntimeClasspath = configurations.create("securedRuntimeClasspath") {
    isCanBeConsumed = false
    isCanBeResolved = true
    extendsFrom(configurations.runtimeClasspath.get(), securedRuntime)
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, feature)
    }
}

val noWsRuntimeClasspath = configurations.create("noWsRuntimeClasspath") {
    isCanBeConsumed = false
    isCanBeResolved = true
    extendsFrom(configurations.runtimeClasspath.get())
    exclude(group = "org.apache.tomcat.embed", module = "tomcat-embed-websocket")
    exclude(group = "jakarta.websocket")
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, feature)
    }
}

val testNoSecurityRuntimeClasspath = configurations.create("testNoSecurityRuntimeClasspath") {
    isCanBeConsumed = false
    isCanBeResolved = true
    extendsFrom(configurations.runtimeClasspath.get())
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, feature)
    }
}

dependencyLocking {
    lockAllConfigurations()
    lockMode.set(LockMode.STRICT)
    ignoredDependencies.add("io.github.izuloom.korda:*")
}

dependencies {
    // Declare ONLY the Spring adapter from Korda; core signalr MUST resolve transitively from sealed repo.
    implementation("io.github.izuloom.korda:signalr-spring:$srVersion")
    implementation("org.springframework:spring-webmvc:7.1.0")
    implementation("org.springframework:spring-websocket:7.1.0")
    implementation("org.apache.tomcat.embed:tomcat-embed-core:11.0.27")
    implementation("org.apache.tomcat.embed:tomcat-embed-websocket:11.0.27")

    // Security is strictly optional on plain MVC: compiled against compileOnly and supplied ONLY on securedRuntimeClasspath.
    compileOnly("org.springframework.security:spring-security-web:7.2.0")
    compileOnly("org.springframework.security:spring-security-config:7.2.0")
    securedRuntime("org.springframework.security:spring-security-web:7.2.0")
    securedRuntime("org.springframework.security:spring-security-config:7.2.0")

    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation("org.springframework.security:spring-security-web:7.2.0")
    testImplementation("org.springframework.security:spring-security-config:7.2.0")

    testNoSecurityRuntimeClasspath(platform("org.junit:junit-bom:6.1.3"))
    testNoSecurityRuntimeClasspath("org.junit.jupiter:junit-jupiter")
    testNoSecurityRuntimeClasspath("org.junit.platform:junit-platform-launcher")
}

fun validateGa27Jvm(
    toolName: String,
    toolFeature: Int,
    toolRuntimeVersion: String,
    toolInstallPath: Path,
    extraArgs: List<String>
) {
    val daemonArgs = ManagementFactory.getRuntimeMXBean().inputArguments
    if (daemonArgs.any { it.contains("--enable-preview") } || extraArgs.any { it.contains("--enable-preview") }) {
        throw GradleException("$toolName rejected: --enable-preview is forbidden")
    }
    val daemonVersion = Runtime.version()
    if (daemonVersion.feature() != feature || daemonVersion.pre().isPresent) {
        throw GradleException("$toolName rejected: Gradle daemon must run GA JDK $feature, got $daemonVersion")
    }
    if (toolFeature != feature || toolRuntimeVersion.lowercase().contains("-ea")) {
        throw GradleException("$toolName rejected: toolchain must be GA JDK $feature, got $toolRuntimeVersion")
    }
    val daemonHome = Path.of(System.getProperty("java.home")).toRealPath()
    val toolHome = toolInstallPath.toRealPath()
    if (daemonHome != toolHome) {
        throw GradleException("$toolName rejected: daemon JDK ($daemonHome) must match toolchain JDK ($toolHome)")
    }
    if (srExpectedJava != null) {
        val actual = "${System.getProperty("java.vendor", "")} ${System.getProperty("java.runtime.version", daemonVersion.toString())}"
        if (actual != srExpectedJava) {
            throw GradleException("$toolName rejected: expected JDK '$srExpectedJava', got '$actual'")
        }
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release.set(feature)
    options.release.disallowChanges()
    options.compilerArgs.addAll(listOf("-parameters", "-Xlint:all", "-Werror"))
    doFirst {
        val meta = javaCompiler.get().metadata
        validateGa27Jvm(
            "JavaCompile($name)",
            meta.languageVersion.asInt(),
            meta.javaRuntimeVersion,
            meta.installationPath.asFile.toPath(),
            options.compilerArgs + options.allCompilerArgs
        )
    }
}

val verifyHostBytecode = tasks.register("verifyHostBytecode") {
    group = "verification"
    description = "Verify every compiled MVC host class file has class-file version 71.0 (Java 27 GA)."
    dependsOn(tasks.compileJava, tasks.compileTestJava)
    val mainClasses = tasks.compileJava.flatMap { it.destinationDirectory }
    val testClasses = tasks.compileTestJava.flatMap { it.destinationDirectory }
    inputs.dir(mainClasses)
    inputs.dir(testClasses)
    doLast {
        val expectedHeader = byteArrayOf(
            0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte(),
            0x00, 0x00, 0x00, 0x47
        )
        var count = 0
        for (dir in listOf(mainClasses.get().asFile.toPath(), testClasses.get().asFile.toPath())) {
            if (Files.isDirectory(dir)) {
                Files.walk(dir).use { stream ->
                    stream.filter { Files.isRegularFile(it) && it.toString().endsWith(".class") }.forEach { path ->
                        count++
                        val header = Files.newInputStream(path).use { it.readNBytes(8) }
                        if (header.size != 8 || !header.contentEquals(expectedHeader)) {
                            throw GradleException("Invalid classfile header in $path (expected 71.0)")
                        }
                    }
                }
            }
        }
        if (count == 0) {
            throw GradleException("No compiled MVC host classes found")
        }
        logger.lifecycle("Verified $count MVC host class files at bytecode version 71.0")
    }
}

fun sha256Hex(file: Path): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))
    return HexFormat.of().formatHex(digest)
}

val writeLaunchClasspaths = tasks.register("writeLaunchClasspaths") {
    group = "build"
    description = "Write resolved runtime classpaths (unsecured, secured, no-ws) and sealed Korda JAR hashes."
    dependsOn(tasks.jar)
    val hostJar = tasks.jar.flatMap { it.archiveFile }
    val outDir = layout.buildDirectory.dir("host-classpath")
    inputs.files(hostJar, configurations.runtimeClasspath, securedRuntimeClasspath, noWsRuntimeClasspath)
    outputs.dir(outDir)
    doLast {
        val dir = outDir.get().asFile.toPath()
        Files.createDirectories(dir)
        val jarFile = hostJar.get().asFile

        val plainFiles = listOf(jarFile) + configurations.runtimeClasspath.get().files
        val securedFiles = listOf(jarFile) + securedRuntimeClasspath.files
        val noWsFiles = listOf(jarFile) + noWsRuntimeClasspath.files

        check(plainFiles.none { it.name.contains("spring-boot") }) { "Plain MVC classpath must never include Spring Boot" }
        check(plainFiles.none { it.name.contains("spring-security") }) { "Unsecured MVC classpath must never include Spring Security" }
        check(securedFiles.none { it.name.contains("spring-boot") }) { "Secured MVC classpath must never include Spring Boot" }
        check(securedFiles.any { it.name.startsWith("spring-security-web-") }) { "Secured MVC classpath missing spring-security-web" }
        check(noWsFiles.none { it.name.contains("tomcat-embed-websocket") }) { "No-WS MVC classpath must exclude tomcat-embed-websocket" }

        Files.writeString(dir.resolve("mvc-unsecured.classpath"), plainFiles.joinToString(File.pathSeparator) { it.absolutePath })
        Files.writeString(dir.resolve("mvc-secured.classpath"), securedFiles.joinToString(File.pathSeparator) { it.absolutePath })
        Files.writeString(dir.resolve("mvc-no-ws.classpath"), noWsFiles.joinToString(File.pathSeparator) { it.absolutePath })

        val coreJar = plainFiles.singleOrNull { it.name == "signalr-$srVersion.jar" }
            ?: throw GradleException("Expected resolved signalr-$srVersion.jar on MVC runtimeClasspath")
        val springJar = plainFiles.singleOrNull { it.name == "signalr-spring-$srVersion.jar" }
            ?: throw GradleException("Expected resolved signalr-spring-$srVersion.jar on MVC runtimeClasspath")

        val props = buildString {
            appendLine("signalr.path=${coreJar.absolutePath}")
            appendLine("signalr.sha256=${sha256Hex(coreJar.toPath())}")
            appendLine("signalr-spring.path=${springJar.absolutePath}")
            appendLine("signalr-spring.sha256=${sha256Hex(springJar.toPath())}")
        }
        Files.writeString(dir.resolve("resolved-korda.properties"), props)
    }
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    failOnNoDiscoveredTests.set(true)
    if (srExpectedJava != null) {
        systemProperty("sr.expectedJava", srExpectedJava)
    }
    addTestListener(object : TestListener {
        override fun afterSuite(suite: TestDescriptor, result: TestResult) {
            if (suite.parent == null && (result.testCount == 0L || result.skippedTestCount != 0L)) {
                throw GradleException("$name ran ${result.testCount} tests with ${result.skippedTestCount} skipped")
            }
        }
    })
    doFirst {
        val meta = javaLauncher.get().metadata
        validateGa27Jvm(
            "Test($name)",
            meta.languageVersion.asInt(),
            meta.javaRuntimeVersion,
            meta.installationPath.asFile.toPath(),
            jvmArgs + allJvmArgs
        )
    }
}

tasks.named<Test>("test") {
    useJUnitPlatform { excludeTags("noSecurity") }
}

val testNoSecurity = tasks.register<Test>("testNoSecurity") {
    group = "verification"
    description = "Run plain MVC host verification with zero Spring Security and zero Spring Boot on classpath."
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.main.get().output + sourceSets.test.get().output + testNoSecurityRuntimeClasspath
    useJUnitPlatform { includeTags("noSecurity") }
}

tasks.check {
    dependsOn(verifyHostBytecode, testNoSecurity, writeLaunchClasspaths)
}
