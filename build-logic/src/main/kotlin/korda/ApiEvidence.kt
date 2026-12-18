package korda

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile

/** One public JVM member parsed from normalized JDK 27 `javap -public -constants -s` output. */
internal data class AbiMember(
    val owner: String,
    val member: String,
    val descriptor: String,
    val declaration: String,
)

/** Normalized ABI listing extracted from a staged library JAR. */
internal data class AbiSnapshot(
    val normalizedText: String,
    val abiSha256: String,
    val classCount: Int,
    val members: List<AbiMember>,
    val topLevelTypes: Set<String>,
)

/** One member-level observation row parsed from a verification JSONL file (ENG-01). */
internal data class MemberObservation(
    val artifact: String,
    val declarationHash: String,
    val binaryOwner: String,
    val member: String,
    val descriptor: String,
    val caseId: String,
    val profile: String,
    val target: String,
    val source: String,
    val test: String,
    val assertion: String,
    val expected: String,
    val observed: String,
    val result: String,
)

/** Composite key uniquely identifying a required member-case-profile-target observation. */
internal data class ObservationKey(
    val artifact: String,
    val binaryOwner: String,
    val member: String,
    val descriptor: String,
    val caseId: String,
    val profile: String,
    val target: String,
)

/** One observed verification cell in a REL-1 matrix evaluation. */
internal data class MatrixCellObservation(
    val cellKey: String,
    val status: String,
    val candidateDigest: String,
    val commit: String,
    val cleanupStatus: String,
    val readbackDigest: String?,
)

/** Closed-set REL-1 decision verdict. */
internal enum class MatrixVerdict { PASS, FAIL, INCOMPLETE }

/** Result of evaluating a closed-set matrix of expected cells against observed cells. */
internal data class MatrixDecision(
    val verdict: MatrixVerdict,
    val findings: List<String>,
)

private val placeholderAssertions = setOf(
    "",
    "todo",
    "tbd",
    "placeholder",
    "pass",
    "ok",
    "verified",
    "the observed result described above",
    "the value described above",
)

private val validObservationResults = setOf("PASS", "FAIL", "SKIPPED", "INCOMPLETE")
private val classHeaderRegex = Regex("""\b(?:class|interface)\s+([.\w$]+)""")

/**
 * Extracts and normalizes the public ABI of [jarPath] using JDK 27 `javap -public -constants -s`,
 * matching `Korda-Design/eng/ci/declarations.py`. Rejects internal package leakage in public APIs.
 */
internal fun extractJarAbi(
    jarPath: Path,
    javapExecutable: File,
    workDir: Path,
    exportedPackages: Set<String>? = null,
): AbiSnapshot {
    val unpackDir = Files.createTempDirectory(workDir.also { Files.createDirectories(it) }, "abi-unpack-")
    try {
        val publicClassFiles = mutableListOf<Path>()
        ZipFile(jarPath.toFile()).use { zip ->
            val classEntries = zip.entries().asSequence()
                .filter { !it.isDirectory && it.name.endsWith(".class") }
                .filter { !it.name.endsWith("package-info.class") && it.name != "module-info.class" }
                .filter { !it.name.startsWith("META-INF/") }
                .filter { entry ->
                    val pkg = entry.name.substringBeforeLast('/', "").replace('/', '.')
                    if (exportedPackages != null) pkg in exportedPackages else ".internal" !in ".$pkg."
                }
                .sortedBy { it.name }
                .toList()
            for (entry in classEntries) {
                val out = unpackDir.resolve(entry.name)
                Files.createDirectories(out.parent)
                zip.getInputStream(entry).use { Files.copy(it, out) }
                publicClassFiles.add(out)
            }
        }
        require(publicClassFiles.isNotEmpty()) { "No public class files found in $jarPath" }

        val cmd = listOf(javapExecutable.absolutePath, "-J-Xmx160m", "-public", "-constants", "-s") +
            publicClassFiles.map { it.toString() }
        val result = consumerProcess(unpackDir.toFile(), cmd, timeout = 120)
        val rawLines = result.output.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("Compiled from") }
            .toList()
        val (lines, publicClassCount) = filterPublicJavapBlocks(rawLines)
        require(publicClassCount > 0) { "No public classes found in $jarPath" }
        val normalized = lines.joinToString("\n", postfix = "\n")
        val sha = librarySha256(normalized.toByteArray(StandardCharsets.UTF_8))
        val parsed = parseNormalizedJavap(lines)
        return AbiSnapshot(
            normalizedText = normalized,
            abiSha256 = sha,
            classCount = publicClassCount,
            members = parsed.first,
            topLevelTypes = parsed.second,
        )
    } finally {
        unpackDir.toFile().deleteRecursively()
    }
}

/**
 * Retains only `public` class/interface/enum/record/annotation blocks from trimmed `javap -public`
 * output, omitting package-private, private nested, and anonymous helper classes.
 */
internal fun filterPublicJavapBlocks(rawLines: List<String>): Pair<List<String>, Int> {
    val kept = mutableListOf<String>()
    var classCount = 0
    var keeping = false
    for (line in rawLines) {
        when {
            line.endsWith(" {") -> {
                keeping = line.startsWith("public ")
                if (keeping) {
                    classCount++
                    kept += line
                }
            }
            line == "}" -> {
                if (keeping) kept += line
                keeping = false
            }
            keeping -> kept += line
        }
    }
    return kept to classCount
}

/** Parses normalized `javap -public -constants -s` lines into member records and outer top-level type names. */
internal fun parseNormalizedJavap(lines: List<String>): Pair<List<AbiMember>, Set<String>> {
    var currentOwner: String? = null
    val seen = mutableSetOf<Triple<String, String, String>>()
    val members = mutableListOf<AbiMember>()
    val topLevels = linkedSetOf<String>()
    for (i in lines.indices) {
        val line = lines[i]
        when {
            line.endsWith(" {") -> {
                val match = classHeaderRegex.find(line)
                    ?: error("Unrecognized javap class header: $line")
                require(currentOwner == null) { "Nested javap class block inside $currentOwner" }
                currentOwner = match.groupValues[1]
                topLevels += currentOwner.substringBefore('$')
            }
            line == "}" -> currentOwner = null
            line.startsWith("descriptor: ") -> {
                val owner = requireNotNull(currentOwner) { "Unowned descriptor at line $i" }
                require(i > 0) { "Descriptor missing declaration line" }
                val descriptor = line.removePrefix("descriptor: ")
                val declaration = lines[i - 1]
                val rawMember = declaration.substringBefore(" = ").substringBefore('(').trimEnd(';').substringAfterLast(' ')
                val memberName = if (rawMember == owner) "<init>" else rawMember
                val identity = Triple(owner, memberName, descriptor)
                require(seen.add(identity)) { "Duplicate ABI descriptor $identity" }
                members += AbiMember(owner, memberName, descriptor, declaration)
            }
        }
    }
    require(currentOwner == null) { "Unclosed javap class block for $currentOwner" }
    return members to topLevels
}

/**
 * Compares [actual] ABI against [expected] ABI semantically (member/descriptor/declaration sets per
 * owner, tolerating compiler member reordering while rejecting any missing, added or altered member,
 * or any `.internal.` signature leakage).
 */
internal fun verifyAbiCompatibility(actual: AbiSnapshot, expected: AbiSnapshot) {
    // Reject internal implementation package leakage in any public declaration or descriptor.
    for (member in actual.members) {
        require(".internal." !in member.declaration && "/internal/" !in member.descriptor) {
            "Internal type leaked into public API signature: ${member.owner}.${member.member} (${member.declaration})"
        }
    }
    val actualByKey = actual.members.associateBy { Triple(it.owner, it.member, it.descriptor) }
    val expectedByKey = expected.members.associateBy { Triple(it.owner, it.member, it.descriptor) }
    val missing = expectedByKey.keys - actualByKey.keys
    val unexpected = actualByKey.keys - expectedByKey.keys
    require(missing.isEmpty() && unexpected.isEmpty()) {
        "ABI member set mismatch.\nMissing: ${missing.sortedBy { it.toString() }}\n" +
            "Unexpected: ${unexpected.sortedBy { it.toString() }}"
    }
    for ((key, exp) in expectedByKey) {
        val act = actualByKey.getValue(key)
        require(act.declaration == exp.declaration) {
            "ABI declaration mismatch for $key:\n  expected: ${exp.declaration}\n  actual:   ${act.declaration}"
        }
    }
    require(actual.topLevelTypes == expected.topLevelTypes) {
        "Exported top-level type mismatch.\nMissing: ${expected.topLevelTypes - actual.topLevelTypes}\n" +
            "Unexpected: ${actual.topLevelTypes - expected.topLevelTypes}"
    }
}

/**
 * Ingests and verifies a UTF-8 JSONL member-coverage report against the required [expectedKeys],
 * [expectedDeclarationHash], and [allowedCases] (ENG-01 & E4).
 */
internal fun verifyMemberObservations(
    jsonlBytes: ByteArray,
    expectedArtifact: String,
    expectedDeclarationHash: String,
    expectedKeys: Set<ObservationKey>,
    allowedCases: Set<String>,
): List<MemberObservation> {
    require(expectedKeys.isNotEmpty()) { "Expected member observation roster must not be empty" }
    require(sha256Pattern.matches(expectedDeclarationHash)) { "Invalid expected declaration hash" }
    val text = String(jsonlBytes, StandardCharsets.UTF_8)
    require(!text.startsWith("\uFEFF")) { "JSONL coverage file must not start with a UTF-8 BOM" }
    val lines = text.lineSequence().filter { it.isNotEmpty() }.toList()
    require(lines.isNotEmpty()) { "Observation JSONL file is empty" }

    val seen = linkedMapOf<ObservationKey, MemberObservation>()
    val observations = mutableListOf<MemberObservation>()
    val requiredFields = setOf(
        "artifact", "declarationHash", "binaryOwner", "member", "descriptor",
        "case", "profile", "target", "source", "test", "assertion", "expected", "observed", "result",
    )

    for ((idx, line) in lines.withIndex()) {
        val row = parseStrictJson(line.toByteArray(StandardCharsets.UTF_8)) as? Map<*, *>
            ?: error("Line ${idx + 1}: expected JSON object")
        require(row.keys == requiredFields) {
            "Line ${idx + 1}: observation fields must be exactly $requiredFields, saw ${row.keys}"
        }
        fun str(field: String): String = (row[field] as? String)?.trim()
            ?: error("Line ${idx + 1}: field '$field' must be a string")

        val obs = MemberObservation(
            artifact = str("artifact"),
            declarationHash = str("declarationHash"),
            binaryOwner = str("binaryOwner"),
            member = str("member"),
            descriptor = str("descriptor"),
            caseId = str("case"),
            profile = str("profile"),
            target = str("target"),
            source = str("source"),
            test = str("test"),
            assertion = str("assertion"),
            expected = str("expected"),
            observed = str("observed"),
            result = str("result"),
        )
        require(obs.artifact == expectedArtifact) {
            "Line ${idx + 1}: foreign artifact '${obs.artifact}', expected '$expectedArtifact'"
        }
        require(obs.declarationHash == expectedDeclarationHash) {
            "Line ${idx + 1}: stale candidate or mismatched declarationHash '${obs.declarationHash}' != '$expectedDeclarationHash'"
        }
        require(obs.caseId in allowedCases) {
            "Line ${idx + 1}: unknown case '${obs.caseId}' outside assigned roster"
        }
        require(obs.result in validObservationResults) {
            "Line ${idx + 1}: unrecognized result '${obs.result}'"
        }
        require(obs.source.isNotEmpty() && obs.test.isNotEmpty()) {
            "Line ${idx + 1}: source and test paths must be non-empty"
        }
        require(obs.assertion.lowercase() !in placeholderAssertions && obs.assertion.length >= 10) {
            "Line ${idx + 1}: placeholder or empty assertion '${obs.assertion}' is forbidden"
        }
        require(obs.result != "SKIPPED") {
            "Line ${idx + 1}: mandatory case '${obs.caseId}' for ${obs.binaryOwner}.${obs.member}${obs.descriptor} was skipped"
        }
        require(obs.result == "PASS") {
            "Line ${idx + 1}: non-PASS result '${obs.result}' for ${obs.binaryOwner}.${obs.member}${obs.descriptor}"
        }
        require(obs.expected == obs.observed) {
            "Line ${idx + 1}: expected '${obs.expected}' != observed '${obs.observed}' for PASS row"
        }

        val key = ObservationKey(
            artifact = obs.artifact,
            binaryOwner = obs.binaryOwner,
            member = obs.member,
            descriptor = obs.descriptor,
            caseId = obs.caseId,
            profile = obs.profile,
            target = obs.target,
        )
        require(key !in seen) { "Line ${idx + 1}: duplicate observation key $key" }
        require(key in expectedKeys) {
            "Line ${idx + 1}: unexpected observation key (wrong binary owner, overload or case) $key"
        }
        seen[key] = obs
        observations += obs
    }

    val missing = expectedKeys - seen.keys
    require(missing.isEmpty()) {
        "Incomplete member coverage: missing ${missing.size} required member-case observations, first: ${missing.first()}"
    }
    return observations
}

/**
 * Evaluates a closed-set REL-1 matrix against [expectedCells], [expectedCommit], and [expectedCandidateDigest].
 *
 * Precedence: FAIL > INCOMPLETE > PASS. Rejects duplicates, foreign keys, commit/digest mismatches,
 * failed assertions, failed cleanup, or readback mismatches as FAIL; missing, skipped, unknown,
 * pending cleanup, or absent readback as INCOMPLETE.
 */
internal fun evaluateMatrix(
    expectedCells: Set<String>,
    observed: List<MatrixCellObservation>,
    expectedCommit: String,
    expectedCandidateDigest: String,
    requireReadback: Boolean = false,
): MatrixDecision {
    require(expectedCells.isNotEmpty()) { "Expected cell roster must not be empty" }
    val findings = mutableListOf<String>()
    var failed = false
    var incomplete = false
    val seen = mutableSetOf<String>()

    for (row in observed) {
        if (row.cellKey !in expectedCells) {
            failed = true
            findings += "UNEXPECTED_CELL:${row.cellKey}"
        }
        if (!seen.add(row.cellKey)) {
            failed = true
            findings += "DUPLICATE_CELL:${row.cellKey}"
        }
        if (row.commit != expectedCommit || row.candidateDigest != expectedCandidateDigest) {
            failed = true
            findings += "IDENTITY_MISMATCH:${row.cellKey}"
        }
        when (row.status) {
            "PASS" -> Unit
            "SKIPPED", "UNKNOWN", "INCOMPLETE" -> {
                incomplete = true
                findings += "NOT_EXECUTED:${row.cellKey}:${row.status}"
            }
            else -> {
                failed = true
                findings += "ASSERTION:${row.cellKey}:${row.status}"
            }
        }
        when (row.cleanupStatus) {
            "CLEAN" -> Unit
            "FAILED" -> {
                failed = true
                findings += "CLEANUP_FAILED:${row.cellKey}"
            }
            else -> {
                incomplete = true
                findings += "CLEANUP_UNKNOWN:${row.cellKey}:${row.cleanupStatus}"
            }
        }
        if (row.readbackDigest != null && row.readbackDigest != expectedCandidateDigest) {
            failed = true
            findings += "PAYLOAD_CHANGED:${row.cellKey}"
        } else if (requireReadback && row.readbackDigest == null) {
            incomplete = true
            findings += "MISSING_READBACK:${row.cellKey}"
        }
    }

    for (missing in (expectedCells - seen).sorted()) {
        incomplete = true
        findings += "MISSING_INPUT:$missing"
    }

    val verdict = when {
        failed -> MatrixVerdict.FAIL
        incomplete -> MatrixVerdict.INCOMPLETE
        else -> MatrixVerdict.PASS
    }
    return MatrixDecision(verdict, findings.sorted())
}
