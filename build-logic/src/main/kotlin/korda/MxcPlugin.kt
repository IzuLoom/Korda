package korda

import org.gradle.api.Plugin
import org.gradle.api.Project

/** Connects producer tasks to the host checks that consume their outputs. */
class MxcPlugin : Plugin<Project> {
    /**
     * Registers component tasks and assembles the verification suites available on the current
     * host.
     */
    override fun apply(project: Project) {
        with(project) {
            configureNative()
            configureGenerators()
            configurePackaging()
            configurePlatformTests()
            configureConsumers()
            configureJvmTests()
            configureLinuxTests()
            configureSchemaTests()
            configurePerformanceTests()
            configureWindowsPerformance()
            configureRelease()
            val linux = System.getProperty("os.name") == "Linux"
            tasks.register("integrationTest") {
                group = "verification"
                description = "Run integration tests supported by this host."
                if (linux) dependsOn("jvmTest", "linuxTest", "securityTest")
                else dependsOn("checkPlatform", "checkPackage")
            }
            tasks.register("checkHost") {
                group = "verification"
                description = "Run the product qualification suites supported by this host."
                dependsOn("build", "checkNative", "checkAbi", "checkSchema", "checkLoader", "checkApi",
                    "integrationTest", "checkConsumers", "checkPackage")
                if (linux) dependsOn("checkCompatibility", "checkExamples", "checkAot")
            }
            tasks.register("checkAll") {
                group = "verification"
                description = "Run every qualification suite for this host, including available performance tests."
                dependsOn("checkHost")
                if (linux) dependsOn("performanceTest")
                if (consumerWindows) dependsOn("windowsPerformanceTest")
            }
            tasks.register("printRehearsalVersion") {
                val versionForRehearsal = providers.gradleProperty("rehearsalVersion")
                doLast { println(versionForRehearsal.get()) }
            }
        }
    }
}
