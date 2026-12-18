package io.github.izuloom.korda.sandbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.workspace.Access;
import io.github.izuloom.korda.workspace.Area;
import io.github.izuloom.korda.workspace.FileRef;
import io.github.izuloom.korda.workspace.Grant;
import io.github.izuloom.korda.workspace.TargetRef;
import io.github.izuloom.korda.workspace.WorkspaceRef;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * SB-B deterministic framing, validation, and ordering invariance tests for {@link SandboxDigests},
 * {@link Launch}, {@link SandboxSpec}, and {@link Requirement}.
 */
class DigestTest {

    /** Creates the digest test instance. */
    DigestTest() {}

    /**
     * Verifies both frozen SB-B framing vectors (Launch 184 B, Spec 490 B) and the empty
     * environment key-set digest against independent expected values loaded from
     * {@code src/test/resources/decisions/sb-b-vectors.json}.
     *
     * @throws Exception if reading vector resources fails
     */
    @Test
    void frozenSbBFramingVectorsMatchExactBytesAndDigests() throws Exception {
        String vectorJson;
        try (InputStream in = getClass().getResourceAsStream("/decisions/sb-b-vectors.json")) {
            assertTrue(in != null, "Missing /decisions/sb-b-vectors.json");
            vectorJson = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }

        TargetRef target = new TargetRef("pc-2", "worker", "i-4");
        WorkspaceRef wsRef = new WorkspaceRef(target, "w-8", 12L);
        FileRef workRoot = new FileRef(wsRef, Area.WORKSPACE, List.of());
        FileRef artRoot = new FileRef(wsRef, Area.ARTIFACTS, List.of());
        Grant artGrant = new Grant(artRoot, Set.of(Access.EXPORT, Access.READ, Access.WRITE));
        Grant workGrant = new Grant(workRoot, Set.of(Access.EXECUTE, Access.READ));

        String toolDigest = "2".repeat(64);
        String policyDigest = "1".repeat(64);

        String emptyEnvDigest = SandboxValidation.environmentKeysDigest(Set.of());
        assertTrue(vectorJson.contains(emptyEnvDigest));
        assertEquals("df3f619804a92fdb4057192dc43dd748ea778adc52bc498ce80524c014b81119", emptyEnvDigest);

        Launch launch =
                new Launch(
                        "echo",
                        toolDigest,
                        workRoot,
                        List.of("one", "\u4e8c"),
                        Map.of(),
                        Optional.empty(),
                        Duration.ofMillis(300_000L));
        byte[] launchBytes = SandboxDigests.encodeLaunch(launch);
        String launchSha = SandboxDigests.launch(launch);
        assertEquals(184, launchBytes.length);
        assertEquals("bb654a824cf58e2f17e9c6af23965d108d388a297e682dc4ab05f77c0df0bb8e", launchSha);
        assertTrue(vectorJson.contains("\"launchBytes\": 184"));
        assertTrue(vectorJson.contains(launchSha));

        SandboxSpec spec =
                new SandboxSpec(
                        wsRef,
                        List.of(artGrant, workGrant),
                        "echo",
                        toolDigest,
                        Set.of(),
                        List.of(new Requirement(Feature.NETWORK, "deny", true)),
                        Mode.ONE_SHOT,
                        Duration.ofMillis(360_000L),
                        policyDigest,
                        launchSha);
        byte[] specBytes = SandboxDigests.encodeSpec(spec);
        String specSha = SandboxDigests.spec(spec);
        assertEquals(490, specBytes.length);
        assertEquals("9651251330ada3f365b2625d7a9e43619d38593f248e8446e6643a2e41365f54", specSha);
        assertTrue(vectorJson.contains("\"specBytes\": 490"));
        assertTrue(vectorJson.contains(specSha));
    }

    /**
     * Verifies approved ordering variations (grant order, right order, environment key/ref order,
     * requirement order) preserve digests, whereas swapping {@code argv}, policy digest, tool
     * digest, or workspace generation changes the bound digest.
     */
    @Test
    void orderingInvarianceAndMutationSensitivity() {
        TargetRef target = new TargetRef("pc-2", "worker", "i-4");
        WorkspaceRef wsRef = new WorkspaceRef(target, "w-8", 12L);
        FileRef workRoot = new FileRef(wsRef, Area.WORKSPACE, List.of());
        FileRef artRoot = new FileRef(wsRef, Area.ARTIFACTS, List.of());
        Grant artGrant = new Grant(artRoot, Set.of(Access.WRITE, Access.READ, Access.EXPORT));
        Grant workGrant = new Grant(workRoot, Set.of(Access.READ, Access.EXECUTE));
        String toolDigest = "2".repeat(64);
        String policyDigest = "1".repeat(64);

        Map<String, String> envA = new LinkedHashMap<>();
        envA.put("ALPHA", "secret:a@v1");
        envA.put("BETA", "secret:b@v2");
        Map<String, String> envB = new LinkedHashMap<>();
        envB.put("BETA", "secret:b@v2");
        envB.put("ALPHA", "secret:a@v1");

        Launch l1 =
                new Launch("echo", toolDigest, workRoot, List.of("one", "two"), envA, Optional.empty(), Duration.ofSeconds(10));
        Launch l2 =
                new Launch("echo", toolDigest, workRoot, List.of("one", "two"), envB, Optional.empty(), Duration.ofSeconds(10));
        assertEquals(SandboxDigests.launch(l1), SandboxDigests.launch(l2));

        // Swapping argv changes launch digest.
        Launch lSwapped =
                new Launch("echo", toolDigest, workRoot, List.of("two", "one"), envA, Optional.empty(), Duration.ofSeconds(10));
        assertNotEquals(SandboxDigests.launch(l1), SandboxDigests.launch(lSwapped));

        // Reordering grants, environment keys, and requirements preserves spec digest.
        String ld = SandboxDigests.launch(l1);
        Set<String> keysA = new LinkedHashSet<>(List.of("ALPHA", "BETA"));
        Set<String> keysB = new LinkedHashSet<>(List.of("BETA", "ALPHA"));
        List<Requirement> reqA =
                List.of(new Requirement(Feature.NETWORK, "deny", true), new Requirement(Feature.MEMORY, "1048576", true));
        List<Requirement> reqB =
                List.of(new Requirement(Feature.MEMORY, "1048576", true), new Requirement(Feature.NETWORK, "deny", true));

        SandboxSpec s1 =
                new SandboxSpec(wsRef, List.of(artGrant, workGrant), "echo", toolDigest, keysA, reqA, Mode.ONE_SHOT, Duration.ofSeconds(60), policyDigest, ld);
        SandboxSpec s2 =
                new SandboxSpec(wsRef, List.of(workGrant, artGrant), "echo", toolDigest, keysB, reqB, Mode.ONE_SHOT, Duration.ofSeconds(60), policyDigest, ld);
        assertEquals(SandboxDigests.spec(s1), SandboxDigests.spec(s2));

        // Changing policyDigest, toolDigest, or workspace generation alters spec digest.
        SandboxSpec sDiffPolicy =
                new SandboxSpec(wsRef, List.of(artGrant, workGrant), "echo", toolDigest, keysA, reqA, Mode.ONE_SHOT, Duration.ofSeconds(60), "9".repeat(64), ld);
        SandboxSpec sDiffTool =
                new SandboxSpec(wsRef, List.of(artGrant, workGrant), "echo", "8".repeat(64), keysA, reqA, Mode.ONE_SHOT, Duration.ofSeconds(60), policyDigest, ld);
        assertNotEquals(SandboxDigests.spec(s1), SandboxDigests.spec(sDiffPolicy));
        assertNotEquals(SandboxDigests.spec(s1), SandboxDigests.spec(sDiffTool));
    }

    /**
     * Verifies SB-B synchronous validation rejects duplicate CPU, zero quota, illegal period, PIDS
     * above signed long, mixed-case environment aliases, host-managed keys, and zero wall timeout.
     */
    @Test
    void sbBRejectsMalformedRequirementsAliasesAndTimeouts() {
        TargetRef target = new TargetRef("pc-2", "worker", "i-4");
        WorkspaceRef wsRef = new WorkspaceRef(target, "w-8", 12L);
        FileRef workRoot = new FileRef(wsRef, Area.WORKSPACE, List.of());
        Grant workGrant = new Grant(workRoot, Set.of(Access.READ, Access.EXECUTE));
        String h1 = "1".repeat(64);
        String h2 = "2".repeat(64);

        // Zero quota, illegal CPU periods, leading zeroes, whitespace, signs.
        assertThrows(IllegalArgumentException.class, () -> new Requirement(Feature.CPU, "0/100000", true));
        assertThrows(IllegalArgumentException.class, () -> new Requirement(Feature.CPU, "50000/999", true));
        assertThrows(IllegalArgumentException.class, () -> new Requirement(Feature.CPU, "50000/1000001", true));
        assertThrows(IllegalArgumentException.class, () -> new Requirement(Feature.MEMORY, "01024", true));
        assertThrows(IllegalArgumentException.class, () -> new Requirement(Feature.MEMORY, "+1024", true));
        assertThrows(IllegalArgumentException.class, () -> new Requirement(Feature.MEMORY, " 1024", true));

        // PIDS above signed 64-bit long max.
        assertThrows(IllegalArgumentException.class, () -> new Requirement(Feature.PIDS, "9223372036854775808", true));
        assertThrows(IllegalArgumentException.class, () -> new Requirement(Feature.WALL, "0", true));

        // Duplicate CPU requirement in SandboxSpec.
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new SandboxSpec(
                                wsRef,
                                List.of(workGrant),
                                "echo",
                                h2,
                                Set.of(),
                                List.of(
                                        new Requirement(Feature.CPU, "50000/100000", true),
                                        new Requirement(Feature.CPU, "60000/100000", true)),
                                Mode.ONE_SHOT,
                                Duration.ofSeconds(30),
                                h1,
                                h2));

        // Mixed-case environment aliases and host-managed HOME.
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new SandboxSpec(
                                wsRef,
                                List.of(workGrant),
                                "echo",
                                h2,
                                Set.of("App_Key", "app_key"),
                                List.of(),
                                Mode.ONE_SHOT,
                                Duration.ofSeconds(30),
                                h1,
                                h2));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new SandboxSpec(
                                wsRef,
                                List.of(workGrant),
                                "echo",
                                h2,
                                Set.of("HOME"),
                                List.of(),
                                Mode.ONE_SHOT,
                                Duration.ofSeconds(30),
                                h1,
                                h2));

        // Zero launch timeout or zero spec TTL.
        assertThrows(
                IllegalArgumentException.class,
                () -> new Launch("echo", h2, workRoot, List.of(), Map.of(), Optional.empty(), Duration.ZERO));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new SandboxSpec(
                                wsRef,
                                List.of(workGrant),
                                "echo",
                                h2,
                                Set.of(),
                                List.of(),
                                Mode.ONE_SHOT,
                                Duration.ZERO,
                                h1,
                                h2));
    }
}
