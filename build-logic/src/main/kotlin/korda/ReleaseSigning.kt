package korda

import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.util.Base64
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.io.path.createDirectories
import kotlin.io.path.readBytes

private const val portal = "https://central.sonatype.com/api/v1/publisher"
private const val centralRepository = "https://repo.maven.apache.org/maven2"
private val releaseChecksums = mapOf("md5" to "MD5", "sha1" to "SHA-1", "sha256" to "SHA-256", "sha512" to "SHA-512")

/** Prepare and verify the Central upload bundle with detached signatures over exactly the tested files. */
internal fun signRelease(artifacts: ReleaseArtifacts, digest: String, bundle: Path, rehearsal: Boolean, workRoot: Path) {
    require(artifacts.digest() == digest) { "Signing input differs from the verified release" }
    bundle.parent.createDirectories()
    require(!bundle.normalize().startsWith(artifacts.repository.normalize())) { "Write the bundle outside the Maven repository" }
    val scratch = Files.createTempDirectory(workRoot.createDirectories(), "gpg-")
    val keyring = scratch.resolve("keyring").createDirectories()
    runCatching { Files.setPosixFilePermissions(keyring, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")) }
    /** Runs an isolated batch GPG command and labels failures with the requested signing operation. */
    fun gpg(action: String, vararg args: String, input: ByteArray = byteArrayOf()): String =
        releaseCommand(
            scratch, listOf("gpg", "--no-options", "--homedir", keyring.fileName.toString(), "--no-tty", "--batch", *args),
            input, "GPG failed to $action"
        )
    try {
        val passphrase = if (rehearsal) "" else System.getenv("MAVEN_GPG_PASSPHRASE")
            ?: error("Missing MAVEN_GPG_PASSPHRASE")
        require(passphrase.none { it in setOf('\n', '\r', '\u0000') }) { "Expected a single-line signing passphrase" }
        val passphraseInput = "$passphrase\n".toByteArray()
        if (rehearsal) {
            gpg("generate a disposable signing key", "--pinentry-mode", "loopback", "--passphrase-fd", "0",
                "--quick-generate-key", "Korda Release Rehearsal <release-rehearsal@example.invalid>",
                "rsa3072", "sign", "1d", input = passphraseInput)
        } else {
            val key = System.getenv("MAVEN_GPG_KEY")?.trim()?.takeIf(String::isNotEmpty) ?: error("Missing MAVEN_GPG_KEY")
            val material = if (key.startsWith("-----BEGIN PGP PRIVATE KEY BLOCK-----")) {
                key.replace("\\r\\n", "\n").replace("\\n", "\n").toByteArray()
            } else {
                try {
                    Base64.getDecoder().decode(key.filterNot(Char::isWhitespace))
                } catch (_: IllegalArgumentException) {
                    error("MAVEN_GPG_KEY must contain an armored or base64-encoded OpenPGP key")
                }
            }
            gpg("import the publishing key", "--import", input = material)
            material.fill(0)
        }
        val fingerprint = gpg("inspect the signing key", "--with-colons", "--list-secret-keys").lines().zipWithNext()
            .filter { (prev, next) -> prev.startsWith("sec:") && next.startsWith("fpr:") }
            .map { (_, next) -> next.split(':')[9] }.singleOrNull()
            ?.takeIf { it.matches(Regex("[0-9A-F]{40}|[0-9A-F]{64}")) } ?: error("Expected exactly one primary signing key")
        val snapshot = artifacts.copyTo(scratch.resolve("candidate"))
        require(snapshot.digest() == digest) { "Signing snapshot differs from the approved candidate" }
        val signatures = scratch.resolve("signatures").createDirectories()
        val pending = scratch.resolve("central.zip")
        ZipOutputStream(Files.newOutputStream(pending)).use { zip ->
            for (path in snapshot.paths) {
                val file = snapshot.repository.resolve(path)
                val signature = signatures.resolve(file.fileName.toString() + ".asc")
                gpg(
                    "sign $path", "--pinentry-mode", "loopback", "--passphrase-fd", "0",
                    "--local-user", fingerprint, "--digest-algo", "SHA256", "--armor",
                    "--detach-sign", "--output", "signatures/${signature.fileName}", "candidate/$path",
                    input = passphraseInput
                )
                zip.putNextEntry(ZipEntry(path))
                Files.copy(file, zip)
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("$path.asc"))
                Files.copy(signature, zip)
                zip.closeEntry()
                for ((extension, algorithm) in releaseChecksums) {
                    zip.putNextEntry(ZipEntry("$path.$extension"))
                    zip.write(releaseHash(file, algorithm).toByteArray(Charsets.US_ASCII))
                    zip.closeEntry()
                }
            }
        }
        ZipFile(pending.toFile()).use { zip ->
            val expected = snapshot.paths.flatMap { path ->
                listOf(path, "$path.asc") + releaseChecksums.keys.map { "$path.$it" }
            }.toSet()
            require(releaseZipFiles(zip) == expected) { "Unexpected Central bundle files" }
            for (path in snapshot.paths) {
                val file = snapshot.repository.resolve(path)
                val hash = zip.getInputStream(zip.getEntry(path)).use { releaseHash(it) }
                require(hash == releaseHash(file)) { "Signed bundle altered $path" }
                for ((extension, algorithm) in releaseChecksums) {
                    val checksum = zip.getInputStream(zip.getEntry("$path.$extension")).bufferedReader().use { it.readText() }
                    require(checksum == releaseHash(file, algorithm)) { "Invalid $extension digest for $path" }
                }
                val signature = zip.getInputStream(zip.getEntry("$path.asc")).use { it.readAllBytes() }
                val status = gpg("verify $path", "--no-auto-key-retrieve", "--status-fd", "1", "--verify", "-",
                    "candidate/$path", input = signature).lineSequence().filter { it.startsWith("[GNUPG:] ") }.toList()
                require(status.none { line ->
                    listOf("EXPKEYSIG", "EXPSIG", "REVKEYSIG").any { line.startsWith("[GNUPG:] $it ") }
                } && status.filter { it.startsWith("[GNUPG:] VALIDSIG ") }.singleOrNull()?.substringAfterLast(' ') == fingerprint) {
                    "A detached signature did not verify with the expected key for $path"
                }
            }
        }
        require(snapshot.digest() == digest && artifacts.digest() == digest) { "Candidate changed during signing" }
        Files.move(pending, bundle, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    } finally {
        runCatching {
            releaseCommand(scratch, listOf("gpgconf", "--homedir", keyring.fileName.toString(), "--kill", "gpg-agent"),
                safeFailure = "Unable to stop the temporary GPG agent")
        }
        scratch.toFile().deleteRecursively()
    }
}

/** Extract and verify the signed bundle's Maven bytes for an independent consumer run. */
internal fun extractSignedMaven(bundle: Path, artifacts: ReleaseArtifacts, target: Path): ReleaseArtifacts {
    val before = artifacts.digest()
    ZipFile(bundle.toFile()).use { zip ->
        releaseZipFiles(zip)
        for (path in artifacts.paths) {
            val file = target.resolve(path)
            file.parent.createDirectories()
            zip.getInputStream(requireNotNull(zip.getEntry(path))).use { Files.copy(it, file) }
        }
    }
    return artifacts.at(target).also {
        require(it.digest() == before) { "Readback did not recover exactly the signed Maven bytes" }
    }
}

internal enum class PublicReleaseState { MISSING, PARTIAL, PUBLISHED }

/** Download official Maven bytes and distinguish missing, partially visible and exact publication states. */
internal fun readPublicRelease(
    artifacts: ReleaseArtifacts, output: Path, hashes: Map<String, String> = artifacts.fingerprints()
): PublicReleaseState {
    val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build()
    return readReleaseFiles(artifacts, output, hashes) { path, temporary ->
        val request = HttpRequest.newBuilder(URI.create("$centralRepository/$path")).timeout(Duration.ofSeconds(45)).GET().build()
        downloadPublicArtifact(client, request, temporary, path.substringAfterLast('/'))
    }
}

/** Check every expected file across all modules. Only an entirely missing release permits an upload. */
internal fun readReleaseFiles(
    artifacts: ReleaseArtifacts, output: Path, hashes: Map<String, String>, download: (String, Path) -> Boolean
): PublicReleaseState {
    require(hashes.keys == artifacts.names && hashes.values.all(releaseDigest::matches)) {
        "Public readback requires expected hashes for every Maven artifact"
    }
    var present = 0
    for (path in artifacts.paths) {
        val name = path.substringAfterLast('/')
        val local = output.resolve(path)
        local.parent.createDirectories()
        val temporary = Files.createTempFile(local.parent, "central-", ".partial")
        withNativeCleanup({ Files.deleteIfExists(temporary) }) {
            if (download(path, temporary)) {
                require(releaseHash(temporary) == hashes[name]) { "Public artifact differs from the approved candidate: $name" }
                Files.move(temporary, local, StandardCopyOption.REPLACE_EXISTING)
                present++
            } else {
                Files.deleteIfExists(local)
            }
        }
    }
    return when (present) {
        artifacts.paths.size -> PublicReleaseState.PUBLISHED
        0 -> PublicReleaseState.MISSING
        else -> PublicReleaseState.PARTIAL
    }
}

/** Downloads the public file, preserving the missing-file status used by release verification. */
private fun downloadPublicArtifact(client: HttpClient, request: HttpRequest, target: Path, name: String): Boolean =
    retryDownload("public Maven artifact $name") {
        try {
            val response = client.send(request, HttpResponse.BodyHandlers.ofInputStream())
            response.body().use { body ->
                when (val status = response.statusCode()) {
                    404 -> false
                    200 -> {
                        Files.copy(body, target, StandardCopyOption.REPLACE_EXISTING)
                        true
                    }
                    else -> {
                        val message = "Maven Central returned HTTP $status for $name"
                        if (isTransientDownloadStatus(status)) throw TransientDownloadException(message)
                        error(message)
                    }
                }
            }
        } catch (failure: IOException) {
            if (isTransientDownloadIoFailure(failure)) {
                throw TransientDownloadException("Connection failed downloading $name", failure)
            }
            throw failure
        }
    }

/** Upload exactly one verified signed bundle and wait for its Central deployment. */
internal fun uploadReleaseBundle(bundle: Path, product: String, version: String) {
    val environment = System.getenv()
    val username = environment.getValue("CENTRAL_USERNAME")
    val password = environment.getValue("CENTRAL_PASSWORD")
    require(username.isNotBlank() && password.isNotBlank()) { "Missing Central Publisher Portal credentials" }
    val authorization = "Bearer " + Base64.getEncoder().encodeToString("$username:$password".toByteArray())
    val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build()
    /** Creates a time-bounded Central Portal request carrying the configured authorization header. */
    fun request(url: String): HttpRequest.Builder = HttpRequest.newBuilder(URI.create(url))
        .timeout(Duration.ofMinutes(5)).header("Authorization", authorization)
    val boundary = "korda-" + UUID.randomUUID()
    val form = HttpRequest.BodyPublishers.concat(
        HttpRequest.BodyPublishers.ofString(
            "--$boundary\r\nContent-Disposition: form-data; name=\"bundle\"; filename=\"central-bundle.zip\"\r\n" +
                "Content-Type: application/octet-stream\r\n\r\n"
        ),
        HttpRequest.BodyPublishers.ofFile(bundle),
        HttpRequest.BodyPublishers.ofString("\r\n--$boundary--\r\n")
    )
    val name = URLEncoder.encode("$product-v$version", Charsets.UTF_8)
    val upload = request("$portal/upload?publishingType=AUTOMATIC&name=$name")
        .header("Content-Type", "multipart/form-data; boundary=$boundary").POST(form).build()
    val response = client.send(upload, HttpResponse.BodyHandlers.ofString())
    require(response.statusCode() == 201) { "Central upload returned HTTP ${response.statusCode()}" }
    val deployment = UUID.fromString(response.body().trim())
    println("Central deployment $deployment")
    val deadline = System.nanoTime() + Duration.ofMinutes(30).toNanos()
    while (System.nanoTime() < deadline) {
        val status = client.send(request("$portal/status?id=$deployment").POST(HttpRequest.BodyPublishers.noBody()).build(),
            HttpResponse.BodyHandlers.ofString())
        require(status.statusCode() == 200) { "Central could not read deployment $deployment (HTTP ${status.statusCode()})" }
        when (val state = releaseJson(status.body())["deploymentState"]) {
            "PUBLISHED" -> return
            "FAILED" -> error("Central rejected deployment $deployment")
            "PENDING", "VALIDATING", "VALIDATED", "PUBLISHING" -> Thread.sleep(15_000)
            else -> error("Unexpected deployment state $state for $deployment")
        }
    }
    error("Central deployment $deployment is still pending")
}
