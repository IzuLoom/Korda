package korda.ci

import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.core.ObjectReadContext
import tools.jackson.core.StreamReadConstraints
import tools.jackson.core.StreamReadFeature
import tools.jackson.core.json.JsonFactory
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

private val titleGrammar = Regex("""^((?:\[[a-z][a-z0-9-]*\])+)[ ]+([^\s\[].*)$""")
private val idPattern = Regex("[a-z][a-z0-9-]*")
private val shaPattern = Regex("[0-9a-f]{40}")

private val jsonFactory: JsonFactory = JsonFactory.builder()
    .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(64).build())
    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
    .build()

/** One host target in the 3-OS parallel consumption matrix. */
data class CiHost(val id: String, val runner: String)

/** Known host targets matching the repository runner labels. */
val libraryHosts: List<CiHost> = listOf(
    CiHost("linux-x64", "ubuntu-26.04"),
    CiHost("macos-arm64", "macos-15"),
    CiHost("windows-x64", "windows-2025"),
)

/** Minimal catalog descriptor required by CI scope routing and upstream staging order. */
data class CiCatalogEntry(
    val id: String,
    val profile: String,
    val release: Int?,
    val publicDeps: List<String> = emptyList(),
    val acceptAlso: List<String> = emptyList(),
)

/** Explicit retirement record authorizing removal of an enabled module from gradle/korda-libraries.json. */
data class CiRetirementRecord(
    val id: String,
    val lastPublicVersion: String,
    val reason: String,
)

/** One changed path pair (oldPath/newPath cover rename, copy, add, modify and delete). */
data class ChangedPath(
    val oldPath: String?,
    val newPath: String?,
)

/** One deterministic consumer scheduling cell sorted stably by (id, host, lane, task). */
data class ConsumerCell(
    val id: String,
    val host: String,
    val runner: String,
    val lane: String,
    val task: String,
    val profile: String,
    val release: Int?,
) {
    /** Stable unique key identifying this matrix cell. */
    val cellKey: String get() = "$id|$host|$lane|$task"
}

/** One selected module staging unit for the parallel stage job. */
data class StageModule(
    val id: String,
    val profile: String,
    val release: Int?,
    val beforeStageTasks: List<String>,
    val stageTask: String,
)

/** Output of [evaluateLibrarySelection] consumed by title.mjs and libraries.yml. */
data class LibrarySelectionPlan(
    val active: Boolean,
    val eventKind: String,
    val legacyTokens: List<String>,
    val legacyTitle: String?,
    val summary: String,
    val selectedLibraries: List<String>,
    val retiredLibraries: List<String>,
    val requiredLibraries: List<String>,
    val modules: List<StageModule>,
    val consumers: List<ConsumerCell>,
)

/** Strict UTF-8 JSON parser rejecting BOMs, duplicate keys and trailing tokens. */
fun parseStrictCiJson(bytes: ByteArray): Any? {
    require(bytes.isNotEmpty()) { "Empty JSON input" }
    require(!(bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte())) {
        "UTF-8 BOM is forbidden"
    }
    jsonFactory.createParser(ObjectReadContext.empty(), bytes).use { parser ->
        val token = parser.nextToken() ?: error("Empty JSON document")
        val value = readValue(parser, token)
        require(parser.nextToken() == null) { "Unexpected trailing JSON token" }
        return value
    }
}

private fun readValue(parser: JsonParser, token: JsonToken): Any? = when (token) {
    JsonToken.START_OBJECT -> {
        val map = linkedMapOf<String, Any?>()
        while (true) {
            val next = parser.nextToken() ?: error("Unterminated object")
            if (next == JsonToken.END_OBJECT) break
            require(next == JsonToken.PROPERTY_NAME) { "Expected property name" }
            val name = parser.currentName()
            require(name !in map) { "Duplicate JSON property '$name'" }
            val valueToken = parser.nextToken() ?: error("Missing value for '$name'")
            map[name] = readValue(parser, valueToken)
        }
        map
    }
    JsonToken.START_ARRAY -> {
        val list = mutableListOf<Any?>()
        while (true) {
            val next = parser.nextToken() ?: error("Unterminated array")
            if (next == JsonToken.END_ARRAY) break
            list += readValue(parser, next)
        }
        list
    }
    JsonToken.VALUE_STRING -> parser.valueAsString
    JsonToken.VALUE_NUMBER_INT -> parser.longValue
    JsonToken.VALUE_NUMBER_FLOAT -> error("Floats are unsupported in strict CI JSON")
    JsonToken.VALUE_TRUE -> true
    JsonToken.VALUE_FALSE -> false
    JsonToken.VALUE_NULL -> null
    else -> error("Unexpected JSON token $token")
}

/** Compact canonical UTF-8 JSON serializer. */
fun encodeCiJson(value: Any?): String {
    val out = ByteArrayOutputStream()
    writeJson(out, value)
    return out.toString(StandardCharsets.UTF_8)
}

private fun writeJson(out: ByteArrayOutputStream, value: Any?) {
    when (value) {
        null -> out.write("null".toByteArray(StandardCharsets.US_ASCII))
        is Boolean -> out.write((if (value) "true" else "false").toByteArray(StandardCharsets.US_ASCII))
        is Int, is Long -> out.write(value.toString().toByteArray(StandardCharsets.US_ASCII))
        is String -> {
            out.write('"'.code)
            for (ch in value) {
                when {
                    ch == '"' -> out.write("\\\"".toByteArray(StandardCharsets.US_ASCII))
                    ch == '\\' -> out.write("\\\\".toByteArray(StandardCharsets.US_ASCII))
                    ch.code < 0x20 -> out.write(("\\u" + ch.code.toString(16).padStart(4, '0')).toByteArray(StandardCharsets.US_ASCII))
                    else -> out.write(ch.toString().toByteArray(StandardCharsets.UTF_8))
                }
            }
            out.write('"'.code)
        }
        is List<*> -> {
            out.write('['.code)
            value.forEachIndexed { idx, item ->
                if (idx > 0) out.write(','.code)
                writeJson(out, item)
            }
            out.write(']'.code)
        }
        is Map<*, *> -> {
            out.write('{'.code)
            value.entries.forEachIndexed { idx, (k, v) ->
                if (idx > 0) out.write(','.code)
                writeJson(out, k as String)
                out.write(':'.code)
                writeJson(out, v)
            }
            out.write('}'.code)
        }
        else -> error("Unsupported JSON type ${value::class.java.name}")
    }
}

/** Loads the 35-artifact catalog from gradle/korda-library-catalog.json. */
fun loadCiCatalog(path: Path): Map<String, CiCatalogEntry> {
    val root = parseStrictCiJson(Files.readAllBytes(path)) as Map<*, *>
    require((root["schema"] as? Long) == 1L) { "Unsupported catalog schema" }
    val list = root["artifacts"] as List<*>
    val map = linkedMapOf<String, CiCatalogEntry>()
    for (item in list) {
        val obj = item as Map<*, *>
        val id = obj["id"] as String
        require(idPattern.matches(id) && id !in map) { "Invalid or duplicate catalog id '$id'" }
        map[id] = CiCatalogEntry(
            id = id,
            profile = obj["profile"] as String,
            release = (obj["release"] as? Long)?.toInt(),
            publicDeps = (obj["public"] as? List<*>)?.map { it as String }.orEmpty(),
            acceptAlso = (obj["acceptAlso"] as? List<*>)?.map { it as String }.orEmpty(),
        )
    }
    return map
}

/**
 * Computes the topological staging order of enabled non-public Korda upstream modules required by
 * [moduleId]'s full acceptance closure (`public + acceptAlso`, followed recursively along `public`
 * edges only). Rejects cycles and non-public upstreams absent from [enabled].
 */
fun upstreamStagingOrder(
    moduleId: String,
    catalog: Map<String, CiCatalogEntry>,
    enabled: Set<String>,
    publicIds: Set<String>,
): List<String> {
    val target = catalog[moduleId] ?: throw IllegalArgumentException("Unknown catalog artifact '$moduleId'")
    val closure = linkedSetOf<String>()
    val queue = java.util.PriorityQueue<String>()
    for (root in target.publicDeps + target.acceptAlso) {
        require(root != moduleId) { "Self-edge in catalog for '$moduleId'" }
        queue.add(root)
    }
    while (queue.isNotEmpty()) {
        val current = queue.poll()
        require(current != moduleId) { "Dependency cycle back to '$moduleId'" }
        if (!closure.add(current)) continue
        val next = catalog[current] ?: continue
        for (dep in next.publicDeps) {
            require(dep != current) { "Self-edge in catalog for '$current'" }
            if (dep !in closure) queue.add(dep)
        }
    }
    val localNeeded = closure.filter { it !in publicIds && it in catalog }.sorted()
    for (id in localNeeded) {
        require(id in enabled) {
            "Required local upstream '$id' for '$moduleId' is neither in public inventory nor enabled in korda-libraries.json"
        }
    }
    val localSet = localNeeded.toSet()
    val indegree = linkedMapOf<String, Int>()
    val dependents = linkedMapOf<String, MutableList<String>>()
    for (id in localNeeded) {
        indegree[id] = 0
        dependents[id] = mutableListOf()
    }
    for (id in localNeeded) {
        for (dep in catalog.getValue(id).publicDeps) {
            if (dep in localSet) {
                indegree[id] = indegree.getValue(id) + 1
                dependents.getValue(dep) += id
            }
        }
    }
    val ready = java.util.PriorityQueue<String>()
    for ((id, deg) in indegree) {
        if (deg == 0) ready.add(id)
    }
    val ordered = mutableListOf<String>()
    while (ready.isNotEmpty()) {
        val id = ready.poll()
        ordered += id
        for (child in dependents.getValue(id)) {
            val nextDeg = indegree.getValue(child) - 1
            indegree[child] = nextDeg
            if (nextDeg == 0) ready.add(child)
        }
    }
    require(ordered.size == localNeeded.size) { "Dependency cycle among local upstreams of '$moduleId': $localNeeded" }
    return ordered
}

/** Parses gradle/korda-libraries.json bytes enforcing exact keys {schema=1, enabled} and strictly increasing IDs. */
fun parseEnabledRegistry(bytes: ByteArray, catalog: Map<String, CiCatalogEntry>): List<String> {
    val root = parseStrictCiJson(bytes) as? Map<*, *> ?: error("Registry must be a JSON object")
    require(root.keys == setOf("schema", "enabled")) {
        "gradle/korda-libraries.json must contain exactly 'schema' and 'enabled'"
    }
    require((root["schema"] as? Long) == 1L) { "Unsupported registry schema" }
    val enabled = (root["enabled"] as? List<*> ?: error("enabled must be an array")).map { item ->
        val id = item as? String ?: error("Non-string library id")
        require(idPattern.matches(id) && id in catalog) { "Unknown library id '$id' in korda-libraries.json" }
        id
    }
    for (i in 1 until enabled.size) {
        require(enabled[i - 1] < enabled[i]) { "korda-libraries.json 'enabled' must be strictly increasing" }
    }
    return enabled
}

/** Parses gradle/korda-library-retirements.json bytes. */
fun parseRetirements(bytes: ByteArray, catalog: Map<String, CiCatalogEntry>): Map<String, CiRetirementRecord> {
    val root = parseStrictCiJson(bytes) as? Map<*, *> ?: error("Retirements must be a JSON object")
    require(root.keys == setOf("schema", "retired")) {
        "gradle/korda-library-retirements.json must contain exactly 'schema' and 'retired'"
    }
    require((root["schema"] as? Long) == 1L) { "Unsupported retirements schema" }
    val rows = root["retired"] as? List<*> ?: error("retired must be an array")
    val result = linkedMapOf<String, CiRetirementRecord>()
    for (row in rows) {
        val obj = row as Map<*, *>
        val id = obj["id"] as String
        require(id in catalog && id !in result) { "Invalid or duplicate retirement id '$id'" }
        val lastVer = obj["lastPublicVersion"] as String
        val reason = (obj["reason"] as String).trim()
        require(lastVer.isNotEmpty() && reason.isNotEmpty()) { "Retirement record for '$id' is incomplete" }
        result[id] = CiRetirementRecord(id, lastVer, reason)
    }
    return result
}

private val trackedRootFiles = setOf(
    "README.md",
    "AGENTS.md",
    "LICENSE",
    ".gitignore",
    ".gitattributes",
    ".editorconfig",
)

private val sharedBuildFiles = setOf(
    "settings.gradle.kts",
    "build.gradle.kts",
    "gradle.properties",
    "gradlew",
    "gradlew.bat",
)

/**
 * Pure deterministic title, path-attribution, and matrix-expansion engine (EB-04, EB-06, E7).
 *
 * Parses the leading bracket tokens once, partitions `[lib-*]` from legacy MXC scopes, validates
 * coverage of all touched paths (both sides of renames/copies/deletions across base ∪ head
 * activation sets), enforces retirement records on removed modules, and emits stably sorted,
 * deduplicated `(id, host, lane, task)` consumer cells.
 */
fun evaluateLibrarySelection(
    title: String,
    eventKind: String,
    baseEnabled: List<String>,
    headEnabled: List<String>,
    retirements: Map<String, CiRetirementRecord>,
    catalog: Map<String, CiCatalogEntry>,
    changes: List<ChangedPath>,
    legacyScopeNames: Set<String>,
    diffTruncated: Boolean = false,
): LibrarySelectionPlan {
    require(eventKind in setOf("pull_request", "push", "merged", "merge_group")) {
        "Unsupported CI event kind '$eventKind'"
    }
    require(!diffTruncated) { "Truncated or incomplete git diff cannot satisfy CI scope selection" }
    require('\r' !in title && '\n' !in title) { "PR title must be a single line" }

    val match = titleGrammar.matchEntire(title)
        ?: throw IllegalArgumentException("Use [scope] Summary or [scope][scope] Summary. See .github/ci/scopes.json.")
    val rawTokens = match.groupValues[1].removePrefix("[").removeSuffix("]").split("][")
    val summary = match.groupValues[2]

    val legacyTokens = mutableListOf<String>()
    val libTokens = mutableListOf<String>()
    for (token in rawTokens) {
        if (token.startsWith("lib-")) {
            libTokens += token
        } else {
            require(token in legacyScopeNames) { "Unknown PR scope [$token]. See .github/ci/scopes.json." }
            legacyTokens += token
        }
    }

    val baseSet = baseEnabled.toSet()
    val headSet = headEnabled.toSet()
    val removedModules = (baseSet - headSet).sorted()
    val addedModules = (headSet - baseSet).sorted()
    val activeUnion = baseSet + headSet

    // Removing a previously enabled module requires an explicit retirement record owned by E1.
    for (removed in removedModules) {
        require(removed in retirements) {
            "Removing enabled library '$removed' requires an explicit retirement entry in gradle/korda-library-retirements.json"
        }
    }

    // Expand [lib-*] tokens.
    val selectedLibSet = linkedSetOf<String>()
    for (token in libTokens) {
        if (token == "lib-all") {
            val allActive = (headSet + removedModules).sorted()
            require(allActive.isNotEmpty()) {
                "Scope [lib-all] cannot be used when no headless libraries are enabled in gradle/korda-libraries.json"
            }
            selectedLibSet += allActive
        } else {
            val id = token.removePrefix("lib-")
            require(id.isNotEmpty() && id in catalog) {
                "Unknown library scope [$token]; '$id' is not in gradle/korda-library-catalog.json"
            }
            require(id in headSet || id in removedModules) {
                "Disabled library scope [$token]; '$id' is not enabled in gradle/korda-libraries.json"
            }
            selectedLibSet += id
        }
    }

    // Attribute both sides of every changed path.
    val requiredLibraries = linkedSetOf<String>()
    var sharedCiTouched = false
    var sharedBuildTouched = false
    for (change in changes) {
        val paths = listOfNotNull(change.oldPath, change.newPath).distinct()
        require(paths.isNotEmpty()) { "ChangedPath must specify oldPath or newPath" }
        for (rawPath in paths) {
            val path = rawPath.trim()
            require(path.isNotEmpty() && !path.startsWith('/') && ".." !in path.split('/')) {
                "Invalid changed path '$rawPath'"
            }
            when {
                path.startsWith("modules/mxc/") -> Unit
                path.startsWith("modules/") -> {
                    val moduleId = path.removePrefix("modules/").substringBefore('/')
                    require(moduleId in catalog) {
                        "Unknown module directory 'modules/$moduleId/' (path: $path)"
                    }
                    require(moduleId in activeUnion) {
                        "Touched disabled library module '$moduleId' (path: $path); enable it in gradle/korda-libraries.json first"
                    }
                    requiredLibraries += moduleId
                }
                path == "gradle/korda-libraries.json" -> {
                    val delta = addedModules + removedModules
                    if (delta.isNotEmpty()) requiredLibraries += delta else requiredLibraries += headEnabled
                    sharedBuildTouched = true
                }
                path == "gradle/korda-library-retirements.json" -> {
                    requiredLibraries += removedModules
                    sharedBuildTouched = true
                }
                path in sharedBuildFiles || path.startsWith("gradle/") || path.startsWith("build-logic/") -> {
                    requiredLibraries += headEnabled
                    sharedBuildTouched = true
                }
                path.startsWith(".github/") -> {
                    requiredLibraries += headEnabled
                    sharedCiTouched = true
                }
                path.startsWith("acceptance/headless/") -> Unit
                path in trackedRootFiles -> Unit
                else -> throw IllegalArgumentException("Unowned repository path blocks scope selection: $path")
            }
        }
    }

    // Require every affected library to be covered by [lib-<id>] or [lib-all]. Legacy [all] cannot hide library edits.
    val missingLibs = (requiredLibraries - selectedLibSet).sorted()
    require(missingLibs.isEmpty()) {
        "PR title is missing required library scope(s): ${missingLibs.joinToString { "[lib-$it]" }} (event=$eventKind)"
    }

    // Keep merge_group lightweight while requiring [ci]/[build] on normal PR/push edits when shared files change.
    if (eventKind != "merge_group") {
        if (sharedCiTouched) {
            val hasCi = legacyTokens.any { it in setOf("ci", "mxc-ci", "mxc-all", "all") }
            require(hasCi) { "Changes under .github/ require [ci] scope in PR title" }
        }
        if (sharedBuildTouched) {
            val hasBuild = legacyTokens.any { it in setOf("build", "mxc-all", "all") }
            require(hasBuild) { "Shared Gradle/build-logic changes require [build] scope in PR title" }
        }
    }

    val retiredSelected = selectedLibSet.filter { it in removedModules }.sorted()
    val activeSelected = selectedLibSet.filter { it in headSet }.sorted()

    val stageModules = activeSelected.map { stageModule(catalog.getValue(it)) }
    val consumerCells = stageModules.flatMap(::consumerCellsFor)

    val legacyTitle = if (legacyTokens.isEmpty()) null else legacyTokens.joinToString("") { "[$it]" } + " " + summary
    return LibrarySelectionPlan(
        // Retirements are checked by title selection. Only surviving projects enter the producer matrix.
        active = stageModules.isNotEmpty(),
        eventKind = eventKind,
        legacyTokens = legacyTokens.distinct(),
        legacyTitle = legacyTitle,
        summary = summary,
        selectedLibraries = activeSelected,
        retiredLibraries = retiredSelected,
        requiredLibraries = requiredLibraries.sorted(),
        modules = stageModules,
        consumers = consumerCells,
    )
}

/** Derives the pre-stage checks and single producer from the protected catalog [entry]. */
fun stageModule(entry: CiCatalogEntry): StageModule {
    val id = entry.id
    return StageModule(
        id, entry.profile, entry.release,
        listOf(":$id:checkBoundaries", ":$id:check", ":$id:javadoc"),
        ":$id:stageMaven",
    )
}

/** Returns all required cells in stable host and lane order for one staged [module]. */
fun consumerCellsFor(module: StageModule): List<ConsumerCell> {
    val id = module.id
    val profileTask = when (module.profile) {
        "platform" -> "alignmentTest"
        "ai-jvm" -> "aiJvmTest"
        "native", "spring-native", "junit-native", "gradle-host" -> "nativeTest"
        else -> throw IllegalArgumentException("Unknown library profile for $id: ${module.profile}")
    }
    val lanes = sortedMapOf(
        "consumers" to "checkConsumers",
        "compatibility" to "checkCompatibility",
        "examples" to "checkExamples",
        "integration" to "integrationTest",
        profileTask to profileTask,
    )
    return libraryHosts.flatMap { host ->
        lanes.map { (lane, task) ->
            ConsumerCell(id, host.id, host.runner, lane, ":$id:$task", module.profile, module.release)
        }
    }
}

/** Reads changed paths and base/head registry files from a real Git repository via argv (no shell). */
fun evaluateGitRepositorySelection(
    repoRoot: Path,
    title: String,
    eventKind: String,
    baseRef: String?,
    headRef: String,
): LibrarySelectionPlan {
    require(Files.isDirectory(repoRoot, LinkOption.NOFOLLOW_LINKS)) { "Missing repository root: $repoRoot" }
    val catalog = loadCiCatalog(repoRoot.resolve("gradle/korda-library-catalog.json"))
    val scopesObj = parseStrictCiJson(Files.readAllBytes(repoRoot.resolve(".github/ci/scopes.json"))) as Map<*, *>
    val legacyScopeNames = scopesObj.keys.map { it as String }.toSet()

    val headSha = runGit(repoRoot, "rev-parse", "--verify", "$headRef^{commit}").trim()
    require(shaPattern.matches(headSha)) { "Invalid head commit '$headRef'" }

    val headRegistry = parseEnabledRegistry(Files.readAllBytes(repoRoot.resolve("gradle/korda-libraries.json")), catalog)
    val retirements = parseRetirements(Files.readAllBytes(repoRoot.resolve("gradle/korda-library-retirements.json")), catalog)

    if (eventKind == "merge_group") {
        return evaluateLibrarySelection(
            title = title,
            eventKind = eventKind,
            baseEnabled = headRegistry,
            headEnabled = headRegistry,
            retirements = retirements,
            catalog = catalog,
            changes = emptyList(),
            legacyScopeNames = legacyScopeNames,
        )
    }

    require(!baseRef.isNullOrBlank()) { "Missing base revision for $eventKind event" }
    val baseSha = runGit(repoRoot, "rev-parse", "--verify", "$baseRef^{commit}").trim()
    require(shaPattern.matches(baseSha)) { "Invalid or missing base commit '$baseRef'" }

    val startCommit = if (eventKind == "pull_request") {
        runGit(repoRoot, "merge-base", baseSha, headSha).trim()
    } else {
        baseSha
    }
    require(shaPattern.matches(startCommit)) { "Could not resolve diff base between $baseSha and $headSha" }

    val baseRegistry = parseEnabledRegistry(
        runGitBytes(repoRoot, "show", "$startCommit:gradle/korda-libraries.json"), catalog,
    )
    val changed = parseGitChanges(
        runGitBytes(repoRoot, "diff", "--name-status", "-z", "--find-renames", "--find-copies-harder", startCommit, headSha),
    )

    return evaluateLibrarySelection(
        title = title,
        eventKind = eventKind,
        baseEnabled = baseRegistry,
        headEnabled = headRegistry,
        retirements = retirements,
        catalog = catalog,
        changes = changed,
        legacyScopeNames = legacyScopeNames,
    ).also { plan ->
        for (id in plan.retiredLibraries) {
            verifyPriorPublication(repoRoot, startCommit, retirements.getValue(id), catalog.getValue(id).profile)
        }
    }
}

/**
 * Uses the public readback inventory already integrated at [base] for a [retirement].
 * The removing change cannot introduce its own proof or replace the reviewed ABI in [repo].
 * A platform [profile] has two descriptors and no Java ABI.
 */
private fun verifyPriorPublication(repo: Path, base: String, retirement: CiRetirementRecord, profile: String) {
    val id = retirement.id
    val version = retirement.lastPublicVersion
    require(Regex("""(0|[1-9]\d*)(\.(0|[1-9]\d*)){2}""").matches(version)) { "Invalid public version for $id" }
    val inventory = parseStrictCiJson(runGitBytes(repo, "show", "$base:gradle/korda-public-inventory.json")) as Map<*, *>
    val source = inventory["source"] as String
    require(inventory["schema"] == 1L && shaPattern.matches(source)) { "Invalid public inventory for $id" }
    runGit(repo, "merge-base", "--is-ancestor", source, base)
    val artifact = (inventory["artifacts"] as List<*>).map { it as Map<*, *> }.singleOrNull { it["id"] == id }
    require(artifact != null && artifact["version"] == version) { "Missing prior public readback for $id:$version" }
    val prefix = "io/github/izuloom/korda/$id/$version/$id-$version"
    val files = (artifact["files"] as List<*>).map { it as Map<*, *> }
    val descriptors = listOf(".pom", ".module")
    val payloads = if (profile == "platform") descriptors else descriptors + listOf(".jar", "-sources.jar", "-javadoc.jar")
    for (suffix in payloads) {
        val file = files.singleOrNull { it["path"] == prefix + suffix }
        require(file != null && (file["bytes"] as Long) > 0 && Regex("[a-f0-9]{64}").matches(file["sha256"] as String)) {
            "Missing prior public payload $prefix$suffix"
        }
    }
    if (profile == "platform") {
        require(files.size == 2) { "Unexpected platform payload for $id" }
        return
    }
    val abi = runGit(repo, "show", "$source:modules/$id/src/test/resources/contracts/abi-baseline.abi")
        .lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n", postfix = "\n")
    val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(abi.toByteArray()))
    require(abi.isNotBlank() && digest == artifact["abiSha256"]) { "Unverified public ABI for $id:$version" }
}

/**
 * Reads NUL-terminated Git name-status [bytes], retaining both paths of copies and moves.
 * Throws for truncated records, invalid UTF-8 and unsupported statuses before any title can pass.
 */
internal fun parseGitChanges(bytes: ByteArray): List<ChangedPath> {
    if (bytes.isEmpty()) return emptyList()
    require(bytes.last() == 0.toByte()) { "Truncated Git path list" }
    val fields = bytes.decodeToString(endIndex = bytes.size - 1, throwOnInvalidSequence = true).split('\u0000')
    val changes = mutableListOf<ChangedPath>()
    var i = 0
    while (i < fields.size) {
        val status = fields[i++]
        val first = requireNotNull(fields.getOrNull(i++)?.takeIf { it.isNotEmpty() }) { "Missing Git path" }
        changes += when {
            status == "A" -> ChangedPath(null, first)
            status == "D" -> ChangedPath(first, null)
            status == "M" || status == "T" -> ChangedPath(first, first)
            status.matches(Regex("[RC][0-9]{1,3}")) -> {
                val second = requireNotNull(fields.getOrNull(i++)?.takeIf { it.isNotEmpty() }) { "Missing Git destination" }
                ChangedPath(first, second)
            }
            else -> throw IllegalArgumentException("Unsupported Git status '$status'")
        }
    }
    return changes
}

/** Decodes the output of Git [args] in [repo], propagating command failures. */
private fun runGit(repo: Path, vararg args: String): String =
    String(runGitBytes(repo, *args), StandardCharsets.UTF_8)

/** Invokes Git [args] directly in [repo] and returns raw stdout, rejecting any nonzero exit. */
private fun runGitBytes(repo: Path, vararg args: String): ByteArray {
    val pb = ProcessBuilder(listOf("git", "-C", repo.toAbsolutePath().toString()) + args)
    pb.redirectErrorStream(false)
    val proc = pb.start()
    val stdout = proc.inputStream.readAllBytes()
    val stderr = proc.errorStream.readAllBytes()
    val exit = proc.waitFor()
    require(exit == 0) {
        "git ${args.joinToString(" ")} failed ($exit): ${String(stderr, StandardCharsets.UTF_8).trim()}"
    }
    return stdout
}
