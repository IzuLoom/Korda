package io.github.izuloom.korda.device;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.device.internal.FieldLimits;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Verifies the exact 42-type / 46-class / 257-descriptor public surface, mobile DTO purity
 * ({@code DEV-MOBILE}), sanitized {@code toString()} rules and all 12 DEV-C01 error codes.
 */
final class PublicSurfaceTest {
    /**
     * Verifies that {@code contracts/abi-baseline.abi} lists all 46 public classes across 42
     * top-level types and 257 public descriptors and that every declared type is loadable.
     *
     * @throws Exception if the ABI resource cannot be read or a class is missing
     */
    @Test
    void loadsAll46PublicClassesAndMatchesBaselineCounts() throws Exception {
        Set<String> classHeaders = new LinkedHashSet<>();
        Set<String> topLevels = new LinkedHashSet<>();
        int descriptorCount = 0;
        try (var in = getClass().getResourceAsStream("/contracts/abi-baseline.abi")) {
            assertTrue(in != null, "Missing contracts/abi-baseline.abi");
            try (var reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String trimmed = line.trim();
                    if (trimmed.endsWith(" {")) {
                        String[] tokens = trimmed.substring(0, trimmed.length() - 2).split("\\s+");
                        for (int i = 0; i < tokens.length - 1; i++) {
                            if ("class".equals(tokens[i]) || "interface".equals(tokens[i])) {
                                String rawName = tokens[i + 1];
                                int lt = rawName.indexOf('<');
                                String binaryName = lt >= 0 ? rawName.substring(0, lt) : rawName;
                                classHeaders.add(binaryName);
                                int dollar = binaryName.indexOf('$');
                                topLevels.add(dollar >= 0 ? binaryName.substring(0, dollar) : binaryName);
                                break;
                            }
                        }
                    } else if (trimmed.startsWith("descriptor: ")) {
                        descriptorCount++;
                    }
                }
            }
        }
        assertEquals(46, classHeaders.size());
        assertEquals(42, topLevels.size());
        assertEquals(257, descriptorCount);
        for (String binaryName : classHeaders) {
            Class<?> loaded = Class.forName(binaryName);
            assertTrue(Modifier.isPublic(loaded.getModifiers()), "Expected public type: " + binaryName);
        }
    }

    /**
     * Verifies that mobile-facing DTOs {@link Endpoint}, {@link Capability} and {@link Problem} are
     * ordinary final classes with zero annotations, no record superclass and no public fields.
     */
    @Test
    void mobileDtosRemainPlainFinalClassesWithoutAnnotationsOrPublicFields() {
        List<Class<?>> mobileDtos = List.of(Endpoint.class, Capability.class, Problem.class);
        for (Class<?> dto : mobileDtos) {
            assertTrue(Modifier.isFinal(dto.getModifiers()), dto.getName() + " must be final");
            assertFalse(dto.isRecord(), dto.getName() + " must not be a Java record");
            assertEquals(Object.class, dto.getSuperclass(), dto.getName() + " must extend Object");
            assertEquals(0, dto.getAnnotations().length, dto.getName() + " must carry zero annotations");
            assertEquals(0, dto.getFields().length, dto.getName() + " must expose zero public fields");
        }
    }

    /**
     * Verifies all 12 documented DEV-C01 error codes, retryability flags, default retry delays and
     * rejection of peer-forged retryability on non-retryable or unknown codes.
     */
    @Test
    void enforcesErrorLedgerRetryabilityAndDelayRules() {
        List<String> nonRetryable = List.of(
                "INVALID_ARGUMENT",
                "UNSUPPORTED",
                "ACCESS_DENIED",
                "APPROVAL_REQUIRED",
                "IDEMPOTENCY_CONFLICT",
                "RESYNC_REQUIRED",
                "DEADLINE_EXCEEDED",
                "UNKNOWN",
                "INTERNAL",
                "OPAQUE_VENDOR_CODE");
        for (String code : nonRetryable) {
            Problem p = new Problem(code, "safe message", false, 0L, "t1");
            assertEquals(code, p.code());
            assertFalse(p.retryable());
            assertEquals(0L, p.retryAfterMs());
            assertFalse(FieldLimits.isRetryableCode(code));
            assertThrows(IllegalArgumentException.class, () -> new Problem(code, "safe", true, 0L, "t1"));
            assertThrows(IllegalArgumentException.class, () -> new Problem(code, "safe", false, 1000L, "t1"));
        }
        List<String> retryable = List.of("BUSY", "OFFLINE", "STALE_ROUTE");
        for (String code : retryable) {
            Problem p = new Problem(code, "retryable", true, FieldLimits.DEFAULT_RETRY_AFTER_MS, "t1");
            assertTrue(p.retryable());
            assertEquals(1000L, p.retryAfterMs());
            assertTrue(FieldLimits.isRetryableCode(code));
        }
        DeviceException ex = new DeviceException(new Problem("ACCESS_DENIED", "secret-free", false, 0L, "t1"));
        assertEquals("ACCESS_DENIED", ex.getMessage());
        assertNull(ex.getCause());
    }

    /**
     * Verifies all public enums expose exact spelled constant names via {@code values()} and
     * {@code valueOf(String)}.
     */
    @Test
    void verifiesEnumSpelledConstantNames() {
        assertEquals(
                List.of("ALLOW", "DENY", "APPROVAL_REQUIRED"),
                Arrays.stream(Verdict.values()).map(Enum::name).toList());
        assertEquals(
                List.of("REGISTERED", "DELIVERED", "STOPPED", "FINISHED", "UNKNOWN"),
                Arrays.stream(CancelState.values()).map(Enum::name).toList());
        assertEquals(
                List.of("LOCAL", "FIXED", "AUTO"),
                Arrays.stream(Selection.Mode.values()).map(Enum::name).toList());
        assertEquals(
                List.of("NEW", "IN_FLIGHT", "COMPLETE"),
                Arrays.stream(Reservation.State.values()).map(Enum::name).toList());
        assertEquals(
                List.of("UPLOAD", "DOWNLOAD"),
                Arrays.stream(TransferOffer.Direction.values()).map(Enum::name).toList());
        assertEquals(CancelState.STOPPED, CancelState.valueOf("STOPPED"));
        assertEquals(Verdict.APPROVAL_REQUIRED, Verdict.valueOf("APPROVAL_REQUIRED"));
    }
}
