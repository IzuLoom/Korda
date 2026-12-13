package korda

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.gradle.api.Project
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.jvm.toolchain.JavaToolchainService
import org.gradle.kotlin.dsl.getByType
import java.io.File
import java.time.Instant
import java.util.zip.ZipFile

/** Check the actual artifacts, including the compiled manifest fingerprints, before any consumer runs. */
internal fun Project.configurePackaging() {
    val output = layout.buildDirectory.dir("repository")
    val evidence = layout.buildDirectory.file("evidence/maven-product.cdx.json")
    val dependencies = configurations.named("runtimeClasspath")
    val licenseList = file("src/packaging/license-inventory.json")
    val probe = file("src/packaging/TrustInventory.java")
    val toolchain = extensions.getByType<JavaPluginExtension>().toolchain
    val java = extensions.getByType<JavaToolchainService>().launcherFor(toolchain)
    val commitTime = providers.environmentVariable("SOURCE_DATE_EPOCH").orElse(providers.exec {
        workingDir(rootDir)
        commandLine("git", "show", "-s", "--format=%ct", "HEAD")
        isIgnoreExitValue = true
    }.standardOutput.asText.map { it.trim().ifBlank { "0" } })
    val rootLicense = rootProject.file("LICENSE")
    val settings = nativeSettings()
    val productVersion = version.toString()
    val productGroup = group.toString()
    val moduleName = name
    tasks.named("stageMaven") {
        inputs.files(licenseList, rootLicense, probe)
        inputs.files(dependencies)
        inputs.property("sourceEpoch", commitTime)
        outputs.file(evidence)
        doLast {
            val files = ReleaseArtifacts(output.get().asFile.toPath(), productGroup, moduleName, productVersion)
            files.fingerprints()
            val licenses = (JsonSlurper().parse(licenseList) as List<*>).map { it as Map<*, *> }
            val args = listOf(java.get().executablePath.asFile.path, "-cp", files.mainJar.toString(), probe.path)
            val process = ProcessBuilder(args).redirectError(ProcessBuilder.Redirect.INHERIT).start()
            val compiled = process.inputStream.bufferedReader().useLines { rows ->
                rows.associate { it.substringBefore('=') to it.substringAfter('=') }
            }
            check(process.waitFor() == 0) { "Could not inspect compiled runtime identities" }
            checkInventory(files, licenses, rootLicense, compiled)
            val runtime = dependencies.get().resolvedConfiguration.resolvedArtifacts
            val components = runtime.sortedBy { it.moduleVersion.id.name }.map { artifact ->
                val id = artifact.moduleVersion.id
                val references = licenses.filter { it["component"] == "${id.name}-${id.version}" }
                require(references.isNotEmpty()) { "Unreviewed dependency $id" }
                val hash = releaseHash(artifact.file.toPath())
                require(references.all { it["dependencyJarSha256"] == null || it["dependencyJarSha256"] == hash })
                bomComponent(id.group, id.name, id.version) + mapOf(
                    "hashes" to listOf(mapOf("alg" to "SHA-256", "content" to hash)),
                    "licenses" to listOf(mapOf("license" to mapOf("id" to "Apache-2.0")))
                )
            }
            require(components.map { "${it["name"]}-${it["version"]}" }.toSet() ==
                licenses.map { it["component"] }.toSet()) { "Dependency cohort does not match packaged notices" }
            val product = bomComponent(productGroup, moduleName, productVersion)
            val edges = listOf(mapOf("ref" to product["bom-ref"], "dependsOn" to components.map { it["bom-ref"] })) +
                components.map { mapOf("ref" to it["bom-ref"], "dependsOn" to emptyList<String>()) }
            val bom = mapOf("bomFormat" to "CycloneDX", "specVersion" to "1.6", "version" to 1,
                "metadata" to mapOf("timestamp" to Instant.ofEpochSecond(commitTime.get().toLong()).toString(),
                    "component" to product), "components" to components, "dependencies" to edges)
            evidence.get().asFile.apply {
                parentFile.mkdirs()
                writeText(JsonOutput.prettyPrint(JsonOutput.toJson(bom)) + "\n")
                settings.validateCycloneDx(nativeObject(toPath()))
            }
        }
    }
}

/** Assign a stable package URL to a Maven dependency or the published library. */
private fun bomComponent(group: String, name: String, version: String): Map<String, String> {
    val purl = "pkg:maven/$group/$name@$version"
    return mapOf("type" to "library", "group" to group, "name" to name, "version" to version,
        "purl" to purl, "bom-ref" to purl)
}

/** Verify exact payloads and prevent unlisted native libraries or build inputs from leaking into a JAR. */
private fun checkInventory(
    artifacts: ReleaseArtifacts, licenses: List<Map<*, *>>, license: File, trust: Map<String, String>
) {
    val root = "META-INF/korda-mxc/"
    val stem = "${artifacts.module}-${artifacts.version}"
    ZipFile(artifacts.mainJar.toFile()).use { jar ->
        val names = releaseZipFiles(jar)
        /** Reads a required candidate JAR entry, failing when the expected resource is missing. */
        fun data(name: String) = jar.getInputStream(requireNotNull(jar.getEntry(name)) { "Missing $name" }).use { it.readBytes() }
        require(names.none { it.endsWith(".rs") || it.endsWith(".c") || it.endsWith(".o") || it.endsWith(".log") })
        require(data("META-INF/MANIFEST.MF").decodeToString().lines().none { it.startsWith("Main-Class:", true) })
        require(data("META-INF/LICENSE").contentEquals(license.readBytes()) && data("META-INF/NOTICE").isNotEmpty())
        verifyNativeImageInventory(names, generatorJson(data(reachabilityMetadata)))
        require(data("META-INF/maven/${artifacts.groupPath.replace('/', '.')}/${artifacts.module}/pom.xml")
            .contentEquals(artifacts.mainJar.resolveSibling("$stem.pom").toFile().readBytes()))
        for (item in licenses) require(generatorHash(data(item["resource"].toString())) == item["sha256"])
        val indexName = "${root}expected-runtimes.json"
        val index = generatorObject(JsonSlurper().parse(data(indexName)))
        val runtimes = generatorObject(index["runtimes"])
        require(index["sdkVersion"] == artifacts.version && trust["SDK_VERSION"] == artifacts.version)
        require(runtimes.isNotEmpty() && runtimes.keys.all { it in nativeLibraries })
        require(trust.keys == runtimes.keys + setOf("SDK_VERSION", "NATIVE_VERSION", "UPSTREAM_COMMIT", "ABI_SHA256", "SCHEMA_SHA256"))
        val declared = mutableSetOf(indexName)
        for ((id, metadata) in runtimes) {
            val prefix = "$root$id/"
            val path = "${prefix}runtime.json"
            declared.add(path)
            val bytes = data(path)
            require(generatorHash(bytes) == trust[id] && trust[id] == generatorObject(metadata)["manifestSha256"])
            val identity = generatorObject(JsonSlurper().parse(bytes))
            require(identity["runtimeId"] == id && identity["sdkVersion"] == artifacts.version &&
                identity["nativeVersion"] == trust["NATIVE_VERSION"] && identity["upstreamCommit"] == trust["UPSTREAM_COMMIT"] &&
                identity["abiManifestSha256"] == trust["ABI_SHA256"]) { "Invalid identity for $id" }
            for (entry in generatorArray(identity["files"]).map(::generatorObject)) {
                val name = prefix + entry["path"]
                val content = data(name)
                require(declared.add(name) && generatorHash(content) == entry["sha256"]) { "Invalid packaged resource $name" }
            }
        }
        require(names.filter { it.startsWith(root) }.toSet() == declared) { "Runtime inventory mismatch" }
    }
    for (kind in listOf("sources", "javadoc")) {
        ZipFile(artifacts.mainJar.resolveSibling("$stem-$kind.jar").toFile()).use { attachment ->
            val entries = releaseZipFiles(attachment)
            require(entries.none { it.startsWith(root) || it.startsWith("META-INF/native-image/") ||
                it.endsWith(".so") || it.endsWith(".dylib") || it.endsWith(".dll") })
            if (kind == "sources") require(entries.any { it.endsWith("/RuntimeExpectations.java") })
            else require("index.html" in entries)
        }
    }
}
