package io.github.izuloom.korda.workspace;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Exhaustive constructor validation, immutability, equality, enum ordering, redacted rendering,
 * and {@link WorkspaceException} sanitization tests covering all public value types and enums
 * (WS-A, WS-B, WS-K).
 */
final class ValueTest {
    private static final String HEX_ONES = "1".repeat(64);
    private static final String HEX_ZEROS = "0".repeat(64);
    private static final String ABC_SHA256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";

    /** Verifies {@link TargetRef} ID validation, value equality, hashCode, and redacted toString. */
    @Test
    void targetRefValidationAndRedaction() {
        TargetRef t1 = new TargetRef("pc-2", "worker", "i-4");
        TargetRef t2 = new TargetRef("pc-2", "worker", "i-4");
        TargetRef t3 = new TargetRef("pc-3", "worker", "i-4");

        assertEquals("pc-2", t1.deviceId());
        assertEquals("worker", t1.applicationId());
        assertEquals("i-4", t1.instanceId());
        assertEquals(t1, t2);
        assertEquals(t1.hashCode(), t2.hashCode());
        assertNotEquals(t1, t3);
        assertEquals("TargetRef[redacted]", t1.toString());
        assertFalse(t1.toString().contains("pc-2"));

        assertThrows(NullPointerException.class, () -> new TargetRef(null, "a", "i"));
        assertThrows(NullPointerException.class, () -> new TargetRef("d", null, "i"));
        assertThrows(NullPointerException.class, () -> new TargetRef("d", "a", null));
        assertThrows(IllegalArgumentException.class, () -> new TargetRef("", "a", "i"));
        assertThrows(IllegalArgumentException.class, () -> new TargetRef("d".repeat(129), "a", "i"));
        assertThrows(IllegalArgumentException.class, () -> new TargetRef("pc/2", "a", "i"));
        assertThrows(IllegalArgumentException.class, () -> new TargetRef("pc 2", "a", "i"));
        assertThrows(IllegalArgumentException.class, () -> new TargetRef("pc.2", "a", "i"));
    }

    /** Verifies {@link WorkspaceRef} positive generation and redacted toString. */
    @Test
    void workspaceRefValidationAndRedaction() {
        TargetRef target = new TargetRef("pc-2", "worker", "i-4");
        WorkspaceRef r1 = new WorkspaceRef(target, "w-8", 12L);
        WorkspaceRef r2 = new WorkspaceRef(target, "w-8", 12L);
        WorkspaceRef r3 = new WorkspaceRef(target, "w-8", 13L);

        assertEquals(target, r1.target());
        assertEquals("w-8", r1.workspaceId());
        assertEquals(12L, r1.generation());
        assertEquals(r1, r2);
        assertEquals(r1.hashCode(), r2.hashCode());
        assertNotEquals(r1, r3);
        assertEquals("WorkspaceRef[redacted]", r1.toString());

        assertThrows(NullPointerException.class, () -> new WorkspaceRef(null, "w-8", 1L));
        assertThrows(NullPointerException.class, () -> new WorkspaceRef(target, null, 1L));
        assertThrows(IllegalArgumentException.class, () -> new WorkspaceRef(target, "w-8", 0L));
        assertThrows(IllegalArgumentException.class, () -> new WorkspaceRef(target, "w-8", -1L));
        assertThrows(IllegalArgumentException.class, () -> new WorkspaceRef(target, "bad/id", 1L));
    }

    /** Verifies exact enum declaration orders and {@code values()}/{@code valueOf(String)}. */
    @Test
    void enumDeclarationsAndOrder() {
        assertArrayEquals(
                new Area[] {Area.WORKSPACE, Area.HOME, Area.TEMP, Area.CACHE, Area.LOGS, Area.ARTIFACTS},
                Area.values());
        assertEquals(Area.ARTIFACTS, Area.valueOf("ARTIFACTS"));
        assertThrows(IllegalArgumentException.class, () -> Area.valueOf("INVALID"));

        assertArrayEquals(
                new Access[] {Access.READ, Access.WRITE, Access.EXECUTE, Access.EXPORT},
                Access.values());
        assertEquals(Access.EXPORT, Access.valueOf("EXPORT"));

        assertArrayEquals(new ReleaseMode[] {ReleaseMode.DISCARD, ReleaseMode.QUARANTINE}, ReleaseMode.values());
        assertEquals(ReleaseMode.QUARANTINE, ReleaseMode.valueOf("QUARANTINE"));

        assertArrayEquals(
                new ReleaseResult[] {ReleaseResult.RELEASED, ReleaseResult.CLEANUP_PENDING},
                ReleaseResult.values());
        assertEquals(ReleaseResult.CLEANUP_PENDING, ReleaseResult.valueOf("CLEANUP_PENDING"));
    }

    /** Verifies {@link FileRef} defensive list copy, immutability, empty root, and redaction. */
    @Test
    void fileRefImmutabilityAndRedaction() {
        WorkspaceRef ws = new WorkspaceRef(new TargetRef("pc-2", "worker", "i-4"), "w-8", 12L);
        List<String> mutable = new ArrayList<>(List.of("reports", "result.xml"));
        FileRef ref = new FileRef(ws, Area.ARTIFACTS, mutable);
        mutable.add("mutated");
        assertEquals(List.of("reports", "result.xml"), ref.segments());
        assertThrows(UnsupportedOperationException.class, () -> ref.segments().add("x"));
        assertEquals("FileRef[redacted]", ref.toString());
        assertEquals(new FileRef(ws, Area.ARTIFACTS, List.of("reports", "result.xml")), ref);

        FileRef areaRoot = new FileRef(ws, Area.WORKSPACE, List.of());
        assertTrue(areaRoot.segments().isEmpty());

        assertThrows(NullPointerException.class, () -> new FileRef(null, Area.WORKSPACE, List.of()));
        assertThrows(NullPointerException.class, () -> new FileRef(ws, null, List.of()));
        assertThrows(NullPointerException.class, () -> new FileRef(ws, Area.WORKSPACE, null));
        List<String> withNull = new ArrayList<>();
        withNull.add(null);
        assertThrows(NullPointerException.class, () -> new FileRef(ws, Area.WORKSPACE, withNull));
    }

    /** Verifies {@link BlobRef} sha256 algorithm, lowercase hex digest, and nonnegative length. */
    @Test
    void blobRefValidationAndRedaction() {
        BlobRef b1 = new BlobRef("sha256", ABC_SHA256, 3L);
        BlobRef b2 = new BlobRef("sha256", ABC_SHA256, 3L);
        BlobRef empty = new BlobRef("sha256", "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", 0L);

        assertEquals("sha256", b1.algorithm());
        assertEquals(ABC_SHA256, b1.digest());
        assertEquals(3L, b1.length());
        assertEquals(b1, b2);
        assertEquals(b1.hashCode(), b2.hashCode());
        assertNotEquals(b1, empty);
        assertEquals("BlobRef[redacted]", b1.toString());

        assertThrows(NullPointerException.class, () -> new BlobRef(null, ABC_SHA256, 3L));
        assertThrows(NullPointerException.class, () -> new BlobRef("sha256", null, 3L));
        assertThrows(IllegalArgumentException.class, () -> new BlobRef("sha512", ABC_SHA256, 3L));
        assertThrows(IllegalArgumentException.class, () -> new BlobRef("sha256", ABC_SHA256.toUpperCase(), 3L));
        assertThrows(IllegalArgumentException.class, () -> new BlobRef("sha256", "abc", 3L));
        assertThrows(IllegalArgumentException.class, () -> new BlobRef("sha256", ABC_SHA256, -1L));
    }

    /** Verifies {@link LeaseId} 64 lowercase hex digits and redacted rendering. */
    @Test
    void leaseIdValidationAndRedaction() {
        LeaseId id = new LeaseId(HEX_ZEROS);
        assertEquals(HEX_ZEROS, id.value());
        assertEquals(new LeaseId(HEX_ZEROS), id);
        assertEquals("LeaseId[redacted]", id.toString());
        assertFalse(id.toString().contains("0000"));

        assertThrows(NullPointerException.class, () -> new LeaseId(null));
        assertThrows(IllegalArgumentException.class, () -> new LeaseId("A".repeat(64)));
        assertThrows(IllegalArgumentException.class, () -> new LeaseId("0".repeat(63)));
        assertThrows(IllegalArgumentException.class, () -> new LeaseId("g".repeat(64)));
    }

    /** Verifies {@link Grant} export constraints, defensive set copy, and redaction. */
    @Test
    void grantValidationAndRedaction() {
        WorkspaceRef ws = new WorkspaceRef(new TargetRef("pc-2", "worker", "i-4"), "w-8", 12L);
        FileRef artifacts = new FileRef(ws, Area.ARTIFACTS, List.of());
        FileRef work = new FileRef(ws, Area.WORKSPACE, List.of());

        Set<Access> mutable = new HashSet<>(Set.of(Access.READ, Access.EXPORT));
        Grant g = new Grant(artifacts, mutable);
        mutable.add(Access.WRITE);
        assertEquals(Set.of(Access.READ, Access.EXPORT), g.rights());
        assertThrows(UnsupportedOperationException.class, () -> g.rights().add(Access.WRITE));
        assertEquals("Grant[redacted]", g.toString());

        assertThrows(NullPointerException.class, () -> new Grant(null, Set.of(Access.READ)));
        assertThrows(NullPointerException.class, () -> new Grant(work, null));
        Set<Access> withNull = new HashSet<>();
        withNull.add(null);
        assertThrows(NullPointerException.class, () -> new Grant(work, withNull));
        assertThrows(IllegalArgumentException.class, () -> new Grant(work, Set.of()));
        assertThrows(IllegalArgumentException.class, () -> new Grant(work, Set.of(Access.READ, Access.EXPORT)));
        assertThrows(IllegalArgumentException.class, () -> new Grant(artifacts, Set.of(Access.EXPORT)));
    }

    /** Verifies {@link CallContext} validation of subject, scopes, IDs, whole-ms deadline, and redaction. */
    @Test
    void callContextValidationAndRedaction() {
        Instant deadline = Instant.ofEpochMilli(1_800_000_600_000L);
        Set<String> scopes = new HashSet<>(Set.of("ws:read", "ws:write"));
        CallContext ctx = new CallContext("u1", scopes, "trace-1", "req-1", deadline, "op1");
        scopes.add("ws:admin");

        assertEquals("u1", ctx.subject());
        assertEquals(Set.of("ws:read", "ws:write"), ctx.scopes());
        assertEquals("trace-1", ctx.traceId());
        assertEquals("req-1", ctx.requestId());
        assertEquals(deadline, ctx.deadline());
        assertEquals("op1", ctx.idempotencyKey());
        assertEquals("CallContext[redacted]", ctx.toString());
        assertThrows(UnsupportedOperationException.class, () -> ctx.scopes().add("x"));

        // Empty scope set is structurally valid (confers no rights at authorization time).
        CallContext emptyScopes = new CallContext("u1", Set.of(), "t1", "r1", deadline, "k1");
        assertTrue(emptyScopes.scopes().isEmpty());

        assertThrows(NullPointerException.class, () -> new CallContext(null, Set.of(), "t1", "r1", deadline, "k1"));
        assertThrows(NullPointerException.class, () -> new CallContext("u1", null, "t1", "r1", deadline, "k1"));
        assertThrows(IllegalArgumentException.class, () -> new CallContext("u\n1", Set.of(), "t1", "r1", deadline, "k1"));
        assertThrows(IllegalArgumentException.class, () -> new CallContext("u1", Set.of("a".repeat(257)), "t1", "r1", deadline, "k1"));
        assertThrows(IllegalArgumentException.class, () -> new CallContext("u1", Set.of(), "t1", "r1", deadline.plusNanos(1), "k1"));
        Set<String> tooMany = new HashSet<>();
        for (int i = 0; i < 257; i++) {
            tooMany.add("s-" + i);
        }
        assertThrows(IllegalArgumentException.class, () -> new CallContext("u1", tooMany, "t1", "r1", deadline, "k1"));
    }

    /** Verifies {@link WorkspaceRequest}, {@link WorkspaceLease}, and {@link WorkspaceView} bounds and redaction. */
    @Test
    void requestLeaseAndViewValidation() {
        TargetRef target = new TargetRef("pc-2", "worker", "i-4");
        WorkspaceRef ws = new WorkspaceRef(target, "w-8", 12L);
        WorkspaceRef otherWs = new WorkspaceRef(target, "w-9", 12L);
        Grant g1 = new Grant(new FileRef(ws, Area.WORKSPACE, List.of()), Set.of(Access.READ));
        Grant g2 = new Grant(new FileRef(ws, Area.ARTIFACTS, List.of()), Set.of(Access.READ, Access.EXPORT));
        Grant foreign = new Grant(new FileRef(otherWs, Area.WORKSPACE, List.of()), Set.of(Access.READ));

        List<Grant> mutableGrants = new ArrayList<>(List.of(g1, g2));
        WorkspaceRequest req = new WorkspaceRequest(ws, mutableGrants, Duration.ofMillis(600_000L), 1024L, HEX_ONES);
        mutableGrants.clear();
        assertEquals(2, req.grants().size());
        assertEquals(Duration.ofMillis(600_000L), req.ttl());
        assertEquals(1024L, req.quotaBytes());
        assertEquals(HEX_ONES, req.policyDigest());
        assertEquals("WorkspaceRequest[redacted]", req.toString());

        assertThrows(IllegalArgumentException.class, () -> new WorkspaceRequest(ws, List.of(), Duration.ofSeconds(10), 1L, HEX_ONES));
        assertThrows(IllegalArgumentException.class, () -> new WorkspaceRequest(ws, List.of(g1, g1), Duration.ofSeconds(10), 1L, HEX_ONES));
        assertThrows(IllegalArgumentException.class, () -> new WorkspaceRequest(ws, List.of(foreign), Duration.ofSeconds(10), 1L, HEX_ONES));
        assertThrows(IllegalArgumentException.class, () -> new WorkspaceRequest(ws, List.of(g1), Duration.ofMillis(999), 1L, HEX_ONES));
        assertThrows(IllegalArgumentException.class, () -> new WorkspaceRequest(ws, List.of(g1), Duration.ofMillis(86_400_001L), 1L, HEX_ONES));
        assertThrows(IllegalArgumentException.class, () -> new WorkspaceRequest(ws, List.of(g1), Duration.ofSeconds(10).plusNanos(1), 1L, HEX_ONES));
        assertThrows(IllegalArgumentException.class, () -> new WorkspaceRequest(ws, List.of(g1), Duration.ofSeconds(10), 0L, HEX_ONES));
        assertThrows(IllegalArgumentException.class, () -> new WorkspaceRequest(ws, List.of(g1), Duration.ofSeconds(10), 1L, "bad"));

        Instant exp = Instant.ofEpochMilli(1_800_000_600_000L);
        WorkspaceLease lease = new WorkspaceLease(new LeaseId(HEX_ZEROS), ws, HEX_ONES, exp);
        assertEquals(new LeaseId(HEX_ZEROS), lease.id());
        assertEquals(ws, lease.ref());
        assertEquals(HEX_ONES, lease.mappingDigest());
        assertEquals(exp, lease.expiresAt());
        assertEquals("WorkspaceLease[redacted]", lease.toString());
        assertThrows(IllegalArgumentException.class, () -> new WorkspaceLease(new LeaseId(HEX_ZEROS), ws, HEX_ONES, exp.plusNanos(5)));

        WorkspaceView view = new WorkspaceView(ws, List.of(g1, g2), exp, HEX_ONES);
        assertEquals(ws, view.ref());
        assertEquals(List.of(g1, g2), view.grants());
        assertEquals(exp, view.expiresAt());
        assertEquals(HEX_ONES, view.mappingDigest());
        assertEquals("WorkspaceView[redacted]", view.toString());
        assertThrows(IllegalArgumentException.class, () -> new WorkspaceView(ws, List.of(), exp, HEX_ONES));
    }

    /** Verifies {@link WorkspaceException#of} accepts only the nine contract codes and strips causes. */
    @Test
    void workspaceExceptionCodesAndSanitization() {
        List<String> validCodes = List.of(
                "ACCESS_DENIED",
                "STALE_WORKSPACE",
                "IDEMPOTENCY_CONFLICT",
                "BUSY",
                "DEADLINE_EXCEEDED",
                "UNSAFE_PATH",
                "LIMIT_EXCEEDED",
                "STORE_UNAVAILABLE",
                "CLOSED");
        for (String code : validCodes) {
            WorkspaceException ex = WorkspaceException.of(code, "trace_01");
            assertEquals(code, ex.code());
            assertEquals(code, ex.getMessage());
            assertEquals("trace_01", ex.traceId());
            assertNull(ex.getCause());
        }
        assertThrows(NullPointerException.class, () -> WorkspaceException.of(null, "trace_01"));
        assertThrows(NullPointerException.class, () -> WorkspaceException.of("BUSY", null));
        assertThrows(IllegalArgumentException.class, () -> WorkspaceException.of("/etc/passwd", "trace_01"));
        assertThrows(IllegalArgumentException.class, () -> WorkspaceException.of("UNKNOWN_CODE", "trace_01"));
        assertThrows(IllegalArgumentException.class, () -> WorkspaceException.of("BUSY", "/secret/path"));
    }
}
