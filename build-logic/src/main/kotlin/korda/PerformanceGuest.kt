package korda

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import kotlin.io.path.*

private const val distro = "ubi9-micro"
private const val release = "1796881810"
private const val registry = "registry.access.redhat.com"
private const val repository = "ubi9/ubi-micro"
private const val fingerprint = "567E347AD0044ADE55BA8A5F199E2F91FD431D51"
private const val manifestHash = "e5cdecd39026e037429dcea296bce24ae71bb2ab4e6737d711fa67cb7b891dcc"

/** A verified performance guest and the environment used to select it. */
internal data class PerformanceGuest(val evidence: PerformanceJson, val environment: Map<String, String>)

/** Verifies the exact OCI descriptor size and digest before any cached blob can be used. */
internal fun verifyPerformanceGuestBlob(file: Path, digest: String, size: Long) {
    require(Regex("sha256:[a-f0-9]{64}").matches(digest)) { "Invalid OCI blob digest" }
    check(file.fileSize() == size && "sha256:${performanceHash(file)}" == digest) {
        "The OCI blob differs from the signed manifest"
    }
}

/** Checks the complete set of private cache files after the last workload exits. */
internal fun verifyPerformanceGuestCache(archive: Path, hashes: Map<String, String>) {
    check(Files.list(archive).use { it.map(Path::name).toList().toSet() } == hashes.keys &&
        hashes.all { (name, digest) ->
            val file = archive / name
            !file.isSymbolicLink() && file.isRegularFile() && performanceHash(file) == digest
        }) { "The LXC guest archive or template metadata changed during measurement" }
}

/** Prepares a private LXC download cache bound to the existing signed UBI fixture. */
internal fun <T> withPerformanceGuest(
    parent: Path, work: Path, env: Map<String, String>, block: (PerformanceGuest) -> T,
): T {
    val workDir = Files.createTempDirectory(work, "ubi-download-")
    val workIdentity = Files.readAttributes(workDir, BasicFileAttributes::class.java)
    Files.setPosixFilePermissions(workDir, PosixFilePermissions.fromString("rwx------"))
    val base = (parent / "ubi9-performance-guest").createDirectory()
    val cache = base / "cache"
    val archive = cache / "download/$distro/$release/amd64/default"
    archive.createDirectories()
    generateSequence(archive) { if (it == base) null else it.parent }.forEach {
        Files.setPosixFilePermissions(it, PosixFilePermissions.fromString("rwxr-xr-x"))
    }
    /** Runs a guest preparation command in the private workspace and requires success. */
    fun command(vararg args: String) = LinuxHost.run(args.toList(), workDir, env, Duration.ofMinutes(3))
        .requireSuccess(args.first())
    /** Downloads one input over HTTPS into the private guest workspace. */
    fun download(url: String, name: String): Path {
        val target = workDir / name
        val args = listOf("curl", "--fail", "--silent", "--show-error", "--location", "--proto", "=https",
            "--proto-redir", "=https", "--max-time", "90", "--output", target.toString(), url)
        retryDownload("performance guest $name") {
            val result = LinuxHost.run(args, workDir, env, Duration.ofMinutes(2))
            if (result.status != 0 && isTransientDownloadFailure(result.stderr)) {
                throw TransientDownloadException(result.stderr)
            }
            result.requireSuccess("curl")
        }
        return target
    }
    try {
        val manifest = download("https://$registry/v2/$repository/manifests/sha256:$manifestHash", "manifest")
        check(performanceHash(manifest) == manifestHash) { "The UBI9 manifest differs from the pinned host manifest" }
        val key = download("https://www.redhat.com/security/data/fd431d51.txt", "key.asc")
        val listed = command("gpg", "--batch", "--homedir", workDir.toString(), "--with-colons", "--show-keys",
            key.toString()).stdout.lineSequence().filter { it.startsWith("fpr:") }.map { it.split(':')[9] }.toList()
        check(listed == listOf(fingerprint)) { "Unexpected Red Hat release key" }
        val keyring = workDir / "keyring"
        command("gpg", "--batch", "--homedir", workDir.toString(), "--dearmor", "--output", keyring.toString(), key.toString())
        val signature = download("https://access.redhat.com/webassets/docker/content/sigstore/$repository@sha256:$manifestHash/signature-1",
            "signature")
        val signed = performanceJson(command("gpgv", "--homedir", workDir.toString(), "--keyring", keyring.toString(),
            "--output", "-", signature.toString()).stdout).objectAt("critical")
        val identity = "$registry/$repository:$release"
        check(signed == mapOf(
            "type" to "atomic container signature", "identity" to mapOf("docker-reference" to identity),
            "image" to mapOf("docker-manifest-digest" to "sha256:$manifestHash"),
        )) { "The OCI signature must bind the repository, version and manifest" }
        val image = performanceJson(manifest.readText())
        val layers = image["layers"] as? List<*> ?: error("Missing pinned OCI layer")
        check(image["schemaVersion"] == 2 && layers.size == 1) { "Expected the pinned single-layer UBI9 Micro image" }
        /**
         * Downloads the selected OCI blob and checks its length and digest against the signed
         * manifest.
         */
        fun blob(descriptor: Map<*, *>, name: String): Path {
            val digest = descriptor["digest"].toString()
            check(Regex("sha256:[a-f0-9]{64}").matches(digest)) { "Invalid OCI blob digest" }
            val file = download("https://$registry/v2/$repository/blobs/$digest", name)
            verifyPerformanceGuestBlob(file, digest, (descriptor["size"] as Number).toLong())
            return file
        }
        val config = performanceJson(blob(image.objectAt("config"), "config.json").readText())
        val layer = layers.single() as Map<*, *>
        check(config["os"] == "linux" && config["architecture"] == "amd64" &&
            layer["mediaType"] == "application/vnd.docker.image.rootfs.diff.tar.gzip")
        val tar = workDir / "layer.tar"
        java.util.zip.GZIPInputStream(blob(layer, "layer.gz").inputStream()).use { input ->
            tar.outputStream().use { output -> input.copyTo(output) }
        }
        val rawHash = performanceHash(tar)
        check(config["rootfs"] == mapOf("type" to "layers", "diff_ids" to listOf("sha256:$rawHash"))) {
            "The unpacked tar differs from the signed configuration"
        }
        val packed = archive / "rootfs.tar.xz"
        command("xz", "--threads=1", "-3", "--keep", tar.toString())
        (workDir / "layer.tar.xz").moveTo(packed)
        command("xz", "--test", packed.toString())
        val common = "lxc.include = LXC_TEMPLATE_CONFIG/common.conf\n"
        val options = "lxc.arch = x86_64\nlxc.init.cmd = /usr/bin/sleep infinity\n"
        (archive / "config").writeText(common + options)
        (archive / "config-user").writeText(common + "lxc.include = LXC_TEMPLATE_CONFIG/userns.conf\n" + options)
        (archive / "build_id").writeText("$manifestHash\n")
        val names = listOf("rootfs.tar.xz", "config", "config-user", "build_id")
        val hashes = names.associateWith { item ->
            Files.setPosixFilePermissions(archive / item, PosixFilePermissions.fromString("r--r--r--"))
            performanceHash(archive / item)
        }
        verifyPerformanceGuestCache(archive, hashes)
        val evidence = mapOf("ociReference" to identity, "architecture" to "amd64", "lxcArchitecture" to "x86_64",
            "signingKey" to fingerprint, "manifestSha256" to manifestHash,
            "configSha256" to image.objectAt("config").getValue("digest").toString().removePrefix("sha256:"),
            "originalLayerSha256" to layer["digest"].toString().removePrefix("sha256:"),
            "uncompressedTarSha256" to rawHash, "uncompressedTarBytes" to tar.fileSize(), "lxcDistribution" to distro,
            "lxcRelease" to release, "archiveBytes" to packed.fileSize(), "archiveSha256" to hashes.getValue("rootfs.tar.xz"),
            "templateConfigSha256" to hashes.getValue("config"), "templateUserConfigSha256" to hashes.getValue("config-user"))
        // Keep a failed live container outside the disposable workload directory.
        val store = parent.resolveSibling(parent.name + "-ubi9-containers").createDirectory()
        Files.setPosixFilePermissions(store, PosixFilePermissions.fromString("rwx------"))
        try {
            env["MXC_TEST_LXC_ROOT_UID"]?.let { uid ->
                check(uid.toIntOrNull()?.let { it >= 0 } == true)
                command("setfacl", "-m", "u:$uid:--x", store.toString())
            }
            return block(PerformanceGuest(evidence, env + mapOf(
                "LXC_CACHE_PATH" to cache.toString(), "LXC_PATH" to store.toString(),
                "MXC_TEST_LXC_DISTRIBUTION" to distro, "MXC_TEST_LXC_RELEASE" to release,
            )))
        } finally {
            Files.delete(store)
            verifyPerformanceGuestCache(archive, hashes)
        }
    } finally {
        deletePerformanceTree(workDir, workIdentity)
    }
}
