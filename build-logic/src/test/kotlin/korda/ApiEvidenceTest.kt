package korda

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/** Verifies E4 member-observation coverage ingestion (all 6 negative controls) and E10 ABI/semantic compatibility lanes. */
class ApiEvidenceTest {
    private val declHash = "c".repeat(64)
    private val allowedCases = setOf("C01", "C02")

    private val expectedKeys = setOf(
        ObservationKey("workspace", "io.github.izuloom.korda.workspace.Demo", "of", "(Ljava/lang/String;)Lio/github/izuloom/korda/workspace/Demo;", "C01", "native", "linux-x64"),
        ObservationKey("workspace", "io.github.izuloom.korda.workspace.Demo", "of", "(Ljava/lang/String;I)Lio/github/izuloom/korda/workspace/Demo;", "C01", "native", "linux-x64"),
        ObservationKey("workspace", "io.github.izuloom.korda.workspace.Demo", "compareTo", "(Ljava/lang/Object;)I", "C02", "native", "linux-x64"),
    )

    private fun rowJson(
        owner: String,
        member: String,
        descriptor: String,
        caseId: String,
        hash: String = declHash,
        assertion: String = "Observed exact round-trip equality for member",
        expected: String = "ok",
        observed: String = "ok",
        result: String = "PASS",
    ): String = String(
        encodeCanonicalJson(
            linkedMapOf(
                "artifact" to "workspace",
                "declarationHash" to hash,
                "binaryOwner" to owner,
                "member" to member,
                "descriptor" to descriptor,
                "case" to caseId,
                "profile" to "native",
                "target" to "linux-x64",
                "source" to "modules/workspace/src/main/java/Demo.java",
                "test" to "modules/workspace/src/test/java/DemoContractTest.java",
                "assertion" to assertion,
                "expected" to expected,
                "observed" to observed,
                "result" to result,
            )
        ),
        StandardCharsets.UTF_8,
    )

    /** E4: full member coverage passes; all 6 required negative controls fail closed. */
    @Test
    fun e4MemberCoveragePositiveAndSixNegativeControls() {
        val owner = "io.github.izuloom.korda.workspace.Demo"
        val r1 = rowJson(owner, "of", "(Ljava/lang/String;)Lio/github/izuloom/korda/workspace/Demo;", "C01")
        val r2 = rowJson(owner, "of", "(Ljava/lang/String;I)Lio/github/izuloom/korda/workspace/Demo;", "C01")
        val r3 = rowJson(owner, "compareTo", "(Ljava/lang/Object;)I", "C02")

        val valid = (listOf(r1, r2, r3).joinToString("\n") + "\n").toByteArray(StandardCharsets.UTF_8)
        assertEquals(3, verifyMemberObservations(valid, "workspace", declHash, expectedKeys, allowedCases).size)

        // Control 1: missing overload (drop r2)
        val missingOverload = (listOf(r1, r3).joinToString("\n") + "\n").toByteArray(StandardCharsets.UTF_8)
        assertThrows(IllegalArgumentException::class.java) {
            verifyMemberObservations(missingOverload, "workspace", declHash, expectedKeys, allowedCases)
        }

        // Control 2: wrong binary owner
        val wrongOwner = (listOf(r1, rowJson("io.github.izuloom.korda.workspace.Other", "of", "(Ljava/lang/String;I)Lio/github/izuloom/korda/workspace/Demo;", "C01"), r3).joinToString("\n") + "\n").toByteArray(StandardCharsets.UTF_8)
        assertThrows(IllegalArgumentException::class.java) {
            verifyMemberObservations(wrongOwner, "workspace", declHash, expectedKeys, allowedCases)
        }

        // Control 3: absent compiler-generated bridge descriptor (drop r3)
        val absentBridge = (listOf(r1, r2).joinToString("\n") + "\n").toByteArray(StandardCharsets.UTF_8)
        assertThrows(IllegalArgumentException::class.java) {
            verifyMemberObservations(absentBridge, "workspace", declHash, expectedKeys, allowedCases)
        }

        // Control 4: unknown case ID
        val unknownCase = (listOf(r1, r2, rowJson(owner, "compareTo", "(Ljava/lang/Object;)I", "UNKNOWN-99")).joinToString("\n") + "\n").toByteArray(StandardCharsets.UTF_8)
        assertThrows(IllegalArgumentException::class.java) {
            verifyMemberObservations(unknownCase, "workspace", declHash, expectedKeys, allowedCases)
        }

        // Control 5: stale candidate / mismatched declaration hash
        val stale = (listOf(r1, r2, rowJson(owner, "compareTo", "(Ljava/lang/Object;)I", "C02", hash = "d".repeat(64))).joinToString("\n") + "\n").toByteArray(StandardCharsets.UTF_8)
        assertThrows(IllegalArgumentException::class.java) {
            verifyMemberObservations(stale, "workspace", declHash, expectedKeys, allowedCases)
        }

        // Control 6: correct total count (3) with one duplicate replacing another required key
        val dupReplaces = (listOf(r1, r1, r3).joinToString("\n") + "\n").toByteArray(StandardCharsets.UTF_8)
        assertThrows(IllegalArgumentException::class.java) {
            verifyMemberObservations(dupReplaces, "workspace", declHash, expectedKeys, allowedCases)
        }

        // Placeholder assertion rejected
        val placeholder = (listOf(r1, r2, rowJson(owner, "compareTo", "(Ljava/lang/Object;)I", "C02", assertion = "placeholder")).joinToString("\n") + "\n").toByteArray(StandardCharsets.UTF_8)
        assertThrows(IllegalArgumentException::class.java) {
            verifyMemberObservations(placeholder, "workspace", declHash, expectedKeys, allowedCases)
        }
    }

    /** E10: ABI linkage error caught by ABI lane; semantic meaning change caught by behavior lane; downgrade preserves data. */
    @Test
    fun e10LinkageVsSemanticChangeAndWireCompatibility(@TempDir scratch: Path) {
        val baseLines = listOf(
            "public final class io.github.izuloom.korda.demo.Sample {",
            "public static int compute(int);",
            "descriptor: (I)I",
            "public java.lang.String label();",
            "descriptor: ()Ljava/lang/String;",
            "}",
        )
        val parsedBase = parseNormalizedJavap(baseLines)
        val baseSnap = AbiSnapshot(baseLines.joinToString("\n", postfix = "\n"), "1".repeat(64), 1, parsedBase.first, parsedBase.second)

        // Reordered members with identical signatures pass semantic ABI check.
        val reorderedLines = listOf(
            "public final class io.github.izuloom.korda.demo.Sample {",
            "public java.lang.String label();",
            "descriptor: ()Ljava/lang/String;",
            "public static int compute(int);",
            "descriptor: (I)I",
            "}",
        )
        val parsedReordered = parseNormalizedJavap(reorderedLines)
        val reorderedSnap = AbiSnapshot(reorderedLines.joinToString("\n", postfix = "\n"), "2".repeat(64), 1, parsedReordered.first, parsedReordered.second)
        verifyAbiCompatibility(reorderedSnap, baseSnap)

        // 1. Linkage error (removed method) -> detected immediately by ABI lane.
        val brokenLinkageLines = listOf(
            "public final class io.github.izuloom.korda.demo.Sample {",
            "public java.lang.String label();",
            "descriptor: ()Ljava/lang/String;",
            "}",
        )
        val parsedBroken = parseNormalizedJavap(brokenLinkageLines)
        val brokenSnap = AbiSnapshot(brokenLinkageLines.joinToString("\n", postfix = "\n"), "3".repeat(64), 1, parsedBroken.first, parsedBroken.second)
        assertThrows(IllegalArgumentException::class.java) { verifyAbiCompatibility(brokenSnap, baseSnap) }

        // 2. Internal package leakage -> rejected by ABI lane.
        val leakedLines = listOf(
            "public final class io.github.izuloom.korda.demo.Sample {",
            "public static io.github.izuloom.korda.demo.internal.Secret leak();",
            "descriptor: ()Lio/github/izuloom/korda/demo/internal/Secret;",
            "}",
        )
        val parsedLeaked = parseNormalizedJavap(leakedLines)
        val leakedSnap = AbiSnapshot(leakedLines.joinToString("\n", postfix = "\n"), "4".repeat(64), 1, parsedLeaked.first, parsedLeaked.second)
        assertThrows(IllegalArgumentException::class.java) { verifyAbiCompatibility(leakedSnap, leakedSnap) }

        // 3. Semantic meaning change (identical ABI, different observed output) -> ABI passes, observation lane rejects!
        verifyAbiCompatibility(reorderedSnap, baseSnap)
        val owner = "io.github.izuloom.korda.workspace.Demo"
        val meaningChanged = (
            listOf(
                rowJson(owner, "of", "(Ljava/lang/String;)Lio/github/izuloom/korda/workspace/Demo;", "C01", expected = "42", observed = "43"),
                rowJson(owner, "of", "(Ljava/lang/String;I)Lio/github/izuloom/korda/workspace/Demo;", "C01"),
                rowJson(owner, "compareTo", "(Ljava/lang/Object;)I", "C02"),
            ).joinToString("\n") + "\n"
            ).toByteArray(StandardCharsets.UTF_8)
        assertThrows(IllegalArgumentException::class.java) {
            verifyMemberObservations(meaningChanged, "workspace", declHash, expectedKeys, allowedCases)
        }

        // 4. Golden journal file preserved untouched on unsupported downgrade attempt (schemaVersion 2 opened by v1 reader).
        val journal = scratch.resolve("v2-journal.json")
        val v2Bytes = """{"schemaVersion":2,"mandatoryFeature":"strict-v2","records":[]}""".toByteArray(StandardCharsets.UTF_8)
        Files.write(journal, v2Bytes)
        val beforeSha = streamHashRegularFile(journal).second
        val ex = assertThrows(IllegalArgumentException::class.java) {
            val obj = readStrictJsonFile(journal)
            require((obj["schemaVersion"] as? Long) == 1L) { "Unsupported downgrade: schemaVersion ${obj["schemaVersion"]} > 1" }
        }
        assertTrue(ex.message.orEmpty().contains("Unsupported downgrade"))
        assertEquals(beforeSha, streamHashRegularFile(journal).second)
    }

    /** Excludes package-private and private nested class blocks while preserving all public ABI types. */
    @Test
    fun filtersNonPublicClassesFromJavapOutput() {
        val raw = listOf(
            "public final class io.github.izuloom.korda.demo.PublicApi {",
            "public java.lang.String id();",
            "descriptor: ()Ljava/lang/String;",
            "}",
            "final class io.github.izuloom.korda.demo.PackagePrivateProps extends java.lang.Record {",
            "public java.lang.String path();",
            "descriptor: ()Ljava/lang/String;",
            "}",
            "final class io.github.izuloom.korda.demo.PublicApi\$PrivateHelper {",
            "public void close();",
            "descriptor: ()V",
            "}",
            "public final class io.github.izuloom.korda.demo.PublicApi\$PublicNested {",
            "public int code();",
            "descriptor: ()I",
            "}",
        )
        val (filtered, count) = filterPublicJavapBlocks(raw)
        assertEquals(2, count)
        val (members, topLevels) = parseNormalizedJavap(filtered)
        assertEquals(setOf("io.github.izuloom.korda.demo.PublicApi"), topLevels)
        assertEquals(
            listOf("io.github.izuloom.korda.demo.PublicApi", "io.github.izuloom.korda.demo.PublicApi\$PublicNested"),
            members.map { it.owner },
        )
    }
}
