package io.github.izuloom.korda.harness.adk.internal.session;

import io.github.izuloom.korda.harness.HarnessException;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.adk.JournalEvent;
import io.github.izuloom.korda.harness.adk.JournalKey;
import io.github.izuloom.korda.harness.adk.JournalSlot;
import io.github.izuloom.korda.harness.adk.ProtectedValue;
import io.github.izuloom.korda.harness.adk.internal.AdkChecks;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.regex.Pattern;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Authenticated encryption, canonical digest, chain prefix, outbox ID, and strict state/envelope
 * validation codec for {@link io.github.izuloom.korda.harness.adk.SessionJournal}.
 *
 * <p>Uses JCA {@code AES/GCM/NoPadding} with fresh 256-bit per-object keys, fresh 12-byte IVs,
 * 128-bit authentication tags, and RFC 8785 JCS AAD binding partition, session, branch, role,
 * sequence, event ID, object reference, object key ID, length, and plaintext SHA-256. Never
 * deserializes arbitrary Java classes.</p>
 */
public final class ProtectedCodec {
    /** AES-GCM authentication tag length in bits. */
    public static final int GCM_TAG_BITS = 128;

    /** AES-GCM initialization vector length in bytes. */
    public static final int GCM_IV_BYTES = 12;

    /** AES-256 data encryption key length in bytes. */
    public static final int AES_KEY_BYTES = 32;

    /** Maximum permitted nesting depth for persisted agent state containers. */
    public static final int MAX_STATE_DEPTH = 16;

    /** Maximum permitted total JSON nodes in persisted agent state. */
    public static final int MAX_STATE_NODES = 4096;

    /** Supported canonical content part kinds for v1 non-live envelopes. */
    public static final List<String> VALID_PART_KINDS =
            List.of("TEXT", "CALL", "RESPONSE", "INLINE", "SIGNATURE");

    private static final Pattern SAFE_SDK_ID = Pattern.compile("^[A-Za-z0-9_-]{1,128}$");
    private static final SecureRandom RNG = new SecureRandom();

    /** Prevents instantiation of this static utility class. */
    private ProtectedCodec() {
        throw new UnsupportedOperationException("ProtectedCodec cannot be instantiated");
    }

    /**
     * Derives the lowercase 64-character hex partition digest {@code hex(P)} matching HNS-01:
     * {@code SHA-256(JCS([namespace, subject, app]))}.
     *
     * @param namespace non-blank authority namespace
     * @param subject resolved authenticated subject (never raw SDK text)
     * @param app non-blank application identifier
     * @return lowercase 64-character SHA-256 hex digest
     */
    public static String partitionHex(String namespace, String subject, String app) {
        AdkChecks.requireNonBlank(namespace, "namespace");
        AdkChecks.requireNonBlank(subject, "subject");
        AdkChecks.requireNonBlank(app, "app");
        return AdkChecks.sha256Utf8(AdkChecks.toJcs(List.of(namespace, subject, app)));
    }

    /**
     * Normalizes an ADK SDK event ID into the strict journal grammar {@code [A-Za-z0-9_-]{1,128}}
     * without colliding with the reserved {@code h_} hash prefix.
     *
     * @param sdkEventId non-blank raw SDK event identifier
     * @return strict journal event identifier
     */
    public static String normalizeEventId(String sdkEventId) {
        AdkChecks.requireNonBlank(sdkEventId, "sdkEventId");
        if (SAFE_SDK_ID.matcher(sdkEventId).matches() && !sdkEventId.startsWith("h_")) {
            return sdkEventId;
        }
        return "h_" + AdkChecks.sha256Utf8(sdkEventId);
    }

    /**
     * Derives the deterministic outbox identifier {@code j_ + SHA-256(JCS([hex(P), s, eventId]))}.
     *
     * @param partitionHex 64-char lowercase hex partition digest
     * @param sessionRef strict ADK session reference
     * @param eventId strict normalized journal event ID
     * @return deterministic 66-character outbox ID
     */
    public static String outboxId(String partitionHex, String sessionRef, String eventId) {
        AdkChecks.requireSha256(partitionHex, "partitionHex");
        AdkChecks.requireSafeId(sessionRef, "sessionRef");
        AdkChecks.requireSafeId(eventId, "eventId");
        return "j_" + AdkChecks.sha256Utf8(AdkChecks.toJcs(List.of(partitionHex, sessionRef, eventId)));
    }

    /**
     * Computes the canonical event digest:
     * {@code hex H(JCS([1, hex(P), s, decimalSeq, eventId, runId, invocationId, author,
     * agentBranch, decimalObservedMs, actionRefs, eventDigest, deltaDigestOrNull, stateDigest]))}.
     */
    public static String eventDigest(
            String partitionHex,
            JournalKey key,
            long seq,
            String eventId,
            RunId runId,
            String invocationId,
            String author,
            String agentBranch,
            Instant occurredAt,
            List<String> actionRefs,
            ProtectedValue eventValue,
            Optional<ProtectedValue> stateDelta,
            ProtectedValue resultingState) {
        AdkChecks.requireSha256(partitionHex, "partitionHex");
        AdkChecks.requireNonNull(key, "key");
        AdkChecks.requirePositive(seq, "seq");
        AdkChecks.requireSafeId(eventId, "eventId");
        AdkChecks.requireNonNull(runId, "runId");
        AdkChecks.requireNonBlank(invocationId, "invocationId");
        AdkChecks.requireNonBlank(author, "author");
        AdkChecks.requireUtf8(agentBranch, "agentBranch");
        AdkChecks.requireNonNull(occurredAt, "occurredAt");
        AdkChecks.requireNonNull(actionRefs, "actionRefs");
        AdkChecks.requireNonNull(eventValue, "eventValue");
        AdkChecks.requireOptional(stateDelta, "stateDelta");
        AdkChecks.requireNonNull(resultingState, "resultingState");
        List<Object> tuple = new ArrayList<>(14);
        tuple.add(1);
        tuple.add(partitionHex);
        tuple.add(key.sessionRef());
        tuple.add(Long.toString(seq));
        tuple.add(eventId);
        tuple.add(runId.value());
        tuple.add(invocationId);
        tuple.add(author);
        tuple.add(agentBranch);
        tuple.add(Long.toString(occurredAt.toEpochMilli()));
        tuple.add(actionRefs);
        tuple.add(eventValue.digest());
        tuple.add(stateDelta.map(ProtectedValue::digest).orElse(null));
        tuple.add(resultingState.digest());
        return AdkChecks.sha256Utf8(AdkChecks.toJcs(tuple));
    }

    /** Computes the canonical event digest from an existing {@link JournalEvent}. */
    public static String eventDigest(String partitionHex, JournalKey key, JournalEvent event) {
        return eventDigest(
                partitionHex,
                key,
                event.seq(),
                event.eventId(),
                event.runId(),
                event.invocationId(),
                event.author(),
                event.agentBranch(),
                event.occurredAt(),
                event.actionRefs(),
                event.event(),
                event.stateDelta(),
                event.resultingState());
    }

    /**
     * Advances the authenticated session chain digest by hashing
     * {@code raw(priorPrefix) || uint64_be(seq) || raw(eventDigest)}.
     *
     * @param priorPrefixHex prior 64-char hex chain digest ({@link AdkChecks#EMPTY_SHA256} at seed)
     * @param seq positive event sequence number
     * @param eventDigestHex 64-char hex event digest
     * @return next 64-char lowercase hex chain prefix digest
     */
    public static String advancePrefixDigest(String priorPrefixHex, long seq, String eventDigestHex) {
        AdkChecks.requireSha256(priorPrefixHex, "priorPrefixHex");
        AdkChecks.requirePositive(seq, "seq");
        AdkChecks.requireSha256(eventDigestHex, "eventDigestHex");
        byte[] prior = AdkChecks.fromHex(priorPrefixHex);
        byte[] ev = AdkChecks.fromHex(eventDigestHex);
        ByteBuffer buf = ByteBuffer.allocate(32 + 8 + 32);
        buf.put(prior);
        buf.putLong(seq);
        buf.put(ev);
        return AdkChecks.sha256Hex(buf.array());
    }

    /**
     * Builds the canonical UTF-8 AAD bytes for a protected object:
     * {@code JCS([1, hex(P), s, sessionId, branchId, role, decimalSeq, eventId, ref, objectKeyId,
     * decimalLength, hex(H(plaintext))])}.
     */
    public static byte[] buildAad(
            String partitionHex,
            JournalSlot slot,
            String objectRef,
            String objectKeyId,
            long length,
            String plaintextDigest) {
        AdkChecks.requireSha256(partitionHex, "partitionHex");
        AdkChecks.requireNonNull(slot, "slot");
        AdkChecks.requireObjectRef(objectRef, "objectRef");
        AdkChecks.requireNonBlank(objectKeyId, "objectKeyId");
        AdkChecks.requireRange(length, 1L, AdkChecks.MAX_JOURNAL_BYTES, "length");
        AdkChecks.requireSha256(plaintextDigest, "plaintextDigest");
        List<Object> aadTuple = List.of(
                1,
                partitionHex,
                slot.key().sessionRef(),
                slot.key().sessionId().value(),
                slot.key().branchId().value(),
                slot.role().name(),
                Long.toString(slot.seq()),
                slot.eventId(),
                objectRef,
                objectKeyId,
                Long.toString(length),
                plaintextDigest);
        return AdkChecks.encodeStrictUtf8(AdkChecks.toJcs(aadTuple));
    }

    /** Generates a fresh 256-bit random AES data key. */
    public static byte[] generateDataKey() {
        byte[] key = new byte[AES_KEY_BYTES];
        RNG.nextBytes(key);
        return key;
    }

    /** Generates a fresh 12-byte random AES-GCM IV. */
    public static byte[] generateIv() {
        byte[] iv = new byte[GCM_IV_BYTES];
        RNG.nextBytes(iv);
        return iv;
    }

    /**
     * Encrypts {@code plaintext} with {@code AES/GCM/NoPadding} (128-bit tag) using a fresh cipher
     * instance and {@code aad}.
     *
     * @param dataKey 32-byte AES-256 key
     * @param iv 12-byte GCM IV
     * @param aad associated authenticated data
     * @param plaintext bytes to seal
     * @return ciphertext with appended 16-byte authentication tag
     * @throws GeneralSecurityException on JCA encryption failure
     */
    public static byte[] seal(byte[] dataKey, byte[] iv, byte[] aad, byte[] plaintext)
            throws GeneralSecurityException {
        if (dataKey.length != AES_KEY_BYTES) {
            throw new IllegalArgumentException("AES-256 key must be 32 bytes");
        }
        if (iv.length != GCM_IV_BYTES) {
            throw new IllegalArgumentException("AES-GCM IV must be 12 bytes");
        }
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        SecretKeySpec keySpec = new SecretKeySpec(dataKey, "AES");
        GCMParameterSpec gcmSpec = new GCMParameterSpec(GCM_TAG_BITS, iv);
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, gcmSpec);
        if (aad != null && aad.length > 0) {
            cipher.updateAAD(aad);
        }
        return cipher.doFinal(plaintext);
    }

    /**
     * Authenticates and decrypts {@code sealed} with {@code AES/GCM/NoPadding} (128-bit tag),
     * releasing zero plaintext bytes on any authentication failure.
     *
     * @param dataKey 32-byte AES-256 key
     * @param iv 12-byte GCM IV
     * @param aad associated authenticated data
     * @param sealed ciphertext with appended 16-byte authentication tag
     * @return authenticated plaintext bytes
     * @throws GeneralSecurityException on tag mismatch or decryption error
     */
    public static byte[] unseal(byte[] dataKey, byte[] iv, byte[] aad, byte[] sealed)
            throws GeneralSecurityException {
        if (dataKey.length != AES_KEY_BYTES) {
            throw new IllegalArgumentException("AES-256 key must be 32 bytes");
        }
        if (iv.length != GCM_IV_BYTES) {
            throw new IllegalArgumentException("AES-GCM IV must be 12 bytes");
        }
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        SecretKeySpec keySpec = new SecretKeySpec(dataKey, "AES");
        GCMParameterSpec gcmSpec = new GCMParameterSpec(GCM_TAG_BITS, iv);
        cipher.init(Cipher.DECRYPT_MODE, keySpec, gcmSpec);
        if (aad != null && aad.length > 0) {
            cipher.updateAAD(aad);
        }
        return cipher.doFinal(sealed);
    }

    /**
     * Wraps a 256-bit data key under a host wrapping key using {@code AES/GCM/NoPadding} bound to
     * {@code (partitionHex, sessionRef, objectRef, objectKeyId)} context.
     */
    public static byte[] wrapDataKey(
            byte[] wrappingKey,
            String partitionHex,
            String sessionRef,
            String objectRef,
            String objectKeyId,
            byte[] dataKey)
            throws GeneralSecurityException {
        byte[] iv = generateIv();
        byte[] aad = wrapContextAad(partitionHex, sessionRef, objectRef, objectKeyId);
        byte[] ct = seal(wrappingKey, iv, aad, dataKey);
        byte[] out = new byte[GCM_IV_BYTES + ct.length];
        System.arraycopy(iv, 0, out, 0, GCM_IV_BYTES);
        System.arraycopy(ct, 0, out, GCM_IV_BYTES, ct.length);
        return out;
    }

    /** Unwraps a previously wrapped 256-bit data key bound to the exact wrapping context. */
    public static byte[] unwrapDataKey(
            byte[] wrappingKey,
            String partitionHex,
            String sessionRef,
            String objectRef,
            String objectKeyId,
            byte[] wrapped)
            throws GeneralSecurityException {
        if (wrapped == null || wrapped.length <= GCM_IV_BYTES + 16 || wrapped.length > 8192) {
            throw new GeneralSecurityException("Invalid wrapped key length");
        }
        byte[] iv = Arrays.copyOfRange(wrapped, 0, GCM_IV_BYTES);
        byte[] ct = Arrays.copyOfRange(wrapped, GCM_IV_BYTES, wrapped.length);
        byte[] aad = wrapContextAad(partitionHex, sessionRef, objectRef, objectKeyId);
        return unseal(wrappingKey, iv, aad, ct);
    }

    /** Builds wrapping context AAD binding partition, sessionRef, objectRef, and objectKeyId. */
    private static byte[] wrapContextAad(
            String partitionHex, String sessionRef, String objectRef, String objectKeyId) {
        String jcs = AdkChecks.toJcs(List.of("wrap.v1", partitionHex, sessionRef, objectRef, objectKeyId));
        return jcs.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Validates and defensively deep-copies an ADK agent state map for checkpoint/resume
     * eligibility (AD-J11): rejects class-bearing values, depth > 16, total nodes > 4096,
     * non-finite floats, and non-string keys.
     *
     * @param input raw state map
     * @param traceId correlation trace ID
     * @return immutable deep-copied canonical map
     * @throws HarnessException with {@code RESUME_UNSUPPORTED} on disallowed values or depth overflow
     */
    public static Map<String, Object> sanitizeAndCopyState(Map<String, ?> input, String traceId) {
        AdkChecks.requireNonNull(input, "input");
        int[] nodes = new int[1];
        Map<String, Object> copied = copyStateMap(input, 1, nodes, traceId);
        return Collections.unmodifiableMap(copied);
    }

    /** Recursively validates and copies a state map within depth and node bounds. */
    private static Map<String, Object> copyStateMap(Map<?, ?> map, int depth, int[] nodes, String traceId) {
        if (depth > MAX_STATE_DEPTH) {
            throw AdkChecks.failure("RESUME_UNSUPPORTED", "Agent state exceeds max depth 16", false, traceId);
        }
        if (++nodes[0] > MAX_STATE_NODES) {
            throw AdkChecks.failure("RESUME_UNSUPPORTED", "Agent state exceeds max nodes 4096", false, traceId);
        }
        TreeMap<String, Object> sorted = new TreeMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (!(entry.getKey() instanceof String k)) {
                throw AdkChecks.failure("RESUME_UNSUPPORTED", "State map key must be String", false, traceId);
            }
            if (k.startsWith("temp:")) {
                continue;
            }
            if ("@class".equals(k) || "class".equals(k) || "@type".equals(k)) {
                throw AdkChecks.failure("RESUME_UNSUPPORTED", "Class-bearing state key forbidden", false, traceId);
            }
            AdkChecks.requireUtf8(k, "stateKey");
            sorted.put(k, copyStateValue(entry.getValue(), depth + 1, nodes, traceId));
        }
        return new LinkedHashMap<>(sorted);
    }

    /** Recursively validates and copies one state value node. */
    private static Object copyStateValue(Object val, int depth, int[] nodes, String traceId) {
        if (depth > MAX_STATE_DEPTH) {
            throw AdkChecks.failure("RESUME_UNSUPPORTED", "Agent state exceeds max depth 16", false, traceId);
        }
        if (++nodes[0] > MAX_STATE_NODES) {
            throw AdkChecks.failure("RESUME_UNSUPPORTED", "Agent state exceeds max nodes 4096", false, traceId);
        }
        if (val == null || val instanceof Boolean) {
            return val;
        }
        if (val instanceof String s) {
            AdkChecks.requireUtf8(s, "stateValue");
            return s;
        }
        if (val instanceof Integer || val instanceof Long || val instanceof Short || val instanceof Byte) {
            return ((Number) val).longValue();
        }
        if (val instanceof BigDecimal bd) {
            return bd.stripTrailingZeros();
        }
        if (val instanceof Double d) {
            if (!Double.isFinite(d)) {
                throw AdkChecks.failure("RESUME_UNSUPPORTED", "Non-finite double in state", false, traceId);
            }
            return d;
        }
        if (val instanceof Float f) {
            if (!Float.isFinite(f)) {
                throw AdkChecks.failure("RESUME_UNSUPPORTED", "Non-finite float in state", false, traceId);
            }
            return (double) f;
        }
        if (val instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(copyStateValue(item, depth + 1, nodes, traceId));
            }
            return Collections.unmodifiableList(out);
        }
        if (val instanceof Map<?, ?> map) {
            return Collections.unmodifiableMap(copyStateMap(map, depth, nodes, traceId));
        }
        throw AdkChecks.failure(
                "RESUME_UNSUPPORTED", "Unsupported class-bearing object in agent state", false, traceId);
    }
}
