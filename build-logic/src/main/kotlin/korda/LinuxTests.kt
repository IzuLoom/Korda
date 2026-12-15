package korda

import org.gradle.api.Project
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.jvm.toolchain.JavaToolchainService
import java.nio.file.Path
import kotlin.io.path.*

/** Native test tools and dependencies for a frozen Maven candidate. */
internal data class LinuxTestInputs(
    val jar: Path,
    val dependencies: List<Path>,
    val java: Path,
    val javac: Path,
    val nativeImage: Path,
    val module: Path,
)

/** Register Linux parity and security plus the shared Native Image checks. */
fun Project.configureLinuxTests() {
    val external = providers.gradleProperty("candidateRepo")
    val repo = external.map { file(it).toPath() }
        .orElse(layout.buildDirectory.dir("repository").map { it.asFile.toPath() })
    val backends = providers.gradleProperty("linuxBackends")
    val tools = extensions.getByType(JavaToolchainService::class.java)
    val toolchain = extensions.getByType(JavaPluginExtension::class.java).toolchain
    val launcher = tools.launcherFor(toolchain)
    val compiler = tools.compilerFor(toolchain)
    val runtime = configurations.named("runtimeClasspath")
    val testCompile = configurations.named("testCompileClasspath")
    val testRuntime = configurations.named("testRuntimeClasspath")
    val module = layout.projectDirectory.asFile.toPath()
    val header = layout.buildDirectory.dir("generated/abi")
    val output = layout.buildDirectory.dir("linux")
    val version = provider { version.toString() }
    val graal = providers.environmentVariable("GRAALVM_HOME").orElse(providers.environmentVariable("JAVA_HOME"))
    val candidate = provider {
        val selected = version.get()
        val jar = repo.get().resolve("io/github/izuloom/korda/mxc/$selected/mxc-$selected.jar")
        check(jar.isRegularFile()) { "Missing staged Maven file $jar" }
        val java = launcher.get().executablePath.asFile.toPath()
        val image = sequenceOf(graal.orNull?.let { Path.of(it, "bin/native-image") }, java.resolveSibling("native-image"),
            LinuxHost.executable("native-image", System.getenv()))
            .filterNotNull().firstOrNull { it.isRegularFile() } ?: error("Native Image is required for Linux qualification")
        LinuxTestInputs(jar, runtime.get().files.map { it.toPath() }, java,
            compiler.get().executablePath.asFile.toPath(), image, module)
    }
    tasks.register("linuxTest") {
        group = "verification"
        description = "Compare Linux JVM and Native Image with independent C ABI replay."
        if (!external.isPresent) dependsOn("stageMaven")
        dependsOn("generateBindings")
        doLast {
            linuxEvidence(output.get().asFile.toPath().resolve("test")) { work, receipt ->
                LinuxHost.withBackends(work, LinuxHost.requested(backends.orNull, linuxProfiles)) { scope ->
                    linuxParity(candidate.get(), testCompile.get().files.map { it.toPath() },
                        testRuntime.get().files.map { it.toPath() }, header.get().asFile.toPath(),
                        work, scope, receipt)
                }
            }
        }
    }
    tasks.register("securityTest") {
        group = "verification"
        description = "Verify Linux isolation, runtime integrity and scoped failure behavior."
        if (!external.isPresent) dependsOn("stageMaven")
        dependsOn("generateBindings", "checkLoader", "checkLoaderAotFixtures", "checkJvmOwnership", "checkJvmErrors",
            "checkJvmCallbacks", "checkJvmIo", "checkJvmPty", "checkJvmPolicy", "devTest", "checkBehaviorAot")
        doLast {
            linuxEvidence(output.get().asFile.toPath().resolve("security")) { work, receipt ->
                LinuxHost.withBackends(work, LinuxHost.requested(backends.orNull, linuxProfiles)) { scope ->
                    linuxSecurity(candidate.get(), header.get().asFile.toPath(), work, scope, receipt)
                }
            }
        }
    }
    tasks.register("checkAot") {
        group = "verification"
        description = "Run Native Image resource, ABI and platform behavior checks."
        dependsOn("checkAotResources")
        if (LinuxHost.isLinuxX64()) dependsOn("checkBehaviorAot", "checkIoPressure")
    }
}
