package io.github.izuloom.korda.harness.internal.data;

import io.github.izuloom.korda.harness.AgentDriver;
import io.github.izuloom.korda.harness.ArtifactDraft;
import io.github.izuloom.korda.harness.ArtifactId;
import io.github.izuloom.korda.harness.ArtifactReceipt;
import io.github.izuloom.korda.harness.ArtifactVersion;
import io.github.izuloom.korda.harness.Artifacts;
import io.github.izuloom.korda.harness.Blob;
import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.Page;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.StoreScope;
import io.github.izuloom.korda.harness.internal.Validation;
import io.github.izuloom.korda.harness.internal.store.ScopeChecks;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Policy-enforcing {@link Artifacts} wrapper around an optional host-supplied artifacts port.
 *
 * <p>Verifies exact SHA-256 digest and byte length before disclosing any bytes from {@link #open},
 * and immediately revokes and closes active readers upon {@link #delete}.</p>
 */
public final class ArtifactService implements Artifacts {
    private static final int MAX_VERIFY_BUFFER_BYTES = 16_777_216;
    private static final HexFormat HEX = HexFormat.of();

    private final Optional<Artifacts> delegate;
    private final AgentDriver driver;
    private final Clock clock;
    private final String app;
    private final ConcurrentHashMap<String, Set<ArtifactId>> revokedArtifacts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<RevocableStream>> openStreams =
            new ConcurrentHashMap<>();

    /**
     * Creates a policy-enforcing {@link ArtifactService}.
     *
     * @param delegate optional host-provided artifacts port
     * @param driver trusted agent driver for authorization
     * @param clock borrowed UTC clock
     * @param app configured application identifier
     */
    public ArtifactService(Optional<Artifacts> delegate, AgentDriver driver, Clock clock, String app) {
        this.delegate = Validation.requireOptional(delegate, "delegate");
        this.driver = Validation.requireNonNull(driver, "driver");
        this.clock = Validation.requireNonNull(clock, "clock");
        this.app = Validation.requireNonBlank(app, "app");
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<ArtifactVersion> createVersion(ArtifactDraft draft, CallContext caller) {
        Validation.requireNonNull(draft, "draft");
        Validation.requireNonNull(caller, "caller");
        if (delegate.isEmpty()) {
            return ScopeChecks.failedStage("UNSUPPORTED", "Artifacts port is not configured", false, caller.traceId());
        }
        Map<String, Object> input = Map.of(
                "logicalId", draft.logicalId(),
                "expectedRevision", Long.toString(draft.expectedRevision()),
                "runId", draft.runId().value(),
                "digest", draft.blob().digest());
        return ScopeChecks.authorize(driver, clock, "Artifacts.createVersion", app, input, caller)
                .thenCompose(scope -> delegate.get().createVersion(draft, caller));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<ArtifactVersion> describe(ArtifactId id, CallContext caller) {
        Validation.requireNonNull(id, "id");
        Validation.requireNonNull(caller, "caller");
        if (delegate.isEmpty()) {
            return ScopeChecks.failedStage("UNSUPPORTED", "Artifacts port is not configured", false, caller.traceId());
        }
        return ScopeChecks.authorize(driver, clock, "Artifacts.describe", app, Map.of("artifactId", id.value()), caller)
                .thenCompose(scope -> {
                    if (isRevoked(scope, id)) {
                        return ScopeChecks.failedStage("GONE", "Artifact has been deleted", false, caller.traceId());
                    }
                    return delegate.get().describe(id, caller);
                });
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Page<ArtifactVersion>> list(RunId id, Cursor cursor, CallContext caller) {
        Validation.requireNonNull(id, "id");
        Validation.requireNonNull(cursor, "cursor");
        Validation.requireNonNull(caller, "caller");
        if (delegate.isEmpty()) {
            return ScopeChecks.failedStage("UNSUPPORTED", "Artifacts port is not configured", false, caller.traceId());
        }
        return ScopeChecks.authorize(
                        driver, clock, "Artifacts.list", app,
                        Map.of("runId", id.value(), "cursor", cursor.value()), caller)
                .thenCompose(scope -> delegate.get().list(id, cursor, caller));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<InputStream> open(ArtifactId id, CallContext caller) {
        Validation.requireNonNull(id, "id");
        Validation.requireNonNull(caller, "caller");
        if (delegate.isEmpty()) {
            return ScopeChecks.failedStage("UNSUPPORTED", "Artifacts port is not configured", false, caller.traceId());
        }
        return ScopeChecks.authorize(driver, clock, "Artifacts.open", app, Map.of("artifactId", id.value()), caller)
                .thenCompose(scope -> {
                    if (isRevoked(scope, id)) {
                        return ScopeChecks.failedStage("GONE", "Artifact has been deleted", false, caller.traceId());
                    }
                    return delegate.get().describe(id, caller).thenCompose(version -> {
                        if (version == null) {
                            return ScopeChecks.failedStage("NOT_FOUND", "Artifact not found", false, caller.traceId());
                        }
                        if (!clock.instant().isBefore(version.source().expiresAt())) {
                            return ScopeChecks.failedStage("GONE", "Artifact has expired", false, caller.traceId());
                        }
                        Blob expectedBlob = version.source().blob();
                        return delegate.get().open(id, caller).thenApply(rawStream ->
                                verifyAndWrap(scope, id, expectedBlob, rawStream, caller.traceId()));
                    });
                });
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<ArtifactReceipt> retain(ArtifactId id, long expectedRevision, CallContext caller) {
        Validation.requireNonNull(id, "id");
        Validation.requireNonNegative(expectedRevision, "expectedRevision");
        Validation.requireNonNull(caller, "caller");
        if (delegate.isEmpty()) {
            return ScopeChecks.failedStage("UNSUPPORTED", "Artifacts port is not configured", false, caller.traceId());
        }
        return ScopeChecks.authorize(
                        driver, clock, "Artifacts.retain", app,
                        Map.of("artifactId", id.value(), "expectedRevision", Long.toString(expectedRevision)), caller)
                .thenCompose(scope -> {
                    if (isRevoked(scope, id)) {
                        return ScopeChecks.failedStage("GONE", "Artifact has been deleted", false, caller.traceId());
                    }
                    return delegate.get().retain(id, expectedRevision, caller);
                });
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<ArtifactReceipt> delete(ArtifactId id, long expectedRevision, CallContext caller) {
        Validation.requireNonNull(id, "id");
        Validation.requireNonNegative(expectedRevision, "expectedRevision");
        Validation.requireNonNull(caller, "caller");
        if (delegate.isEmpty()) {
            return ScopeChecks.failedStage("UNSUPPORTED", "Artifacts port is not configured", false, caller.traceId());
        }
        return ScopeChecks.authorize(
                        driver, clock, "Artifacts.delete", app,
                        Map.of("artifactId", id.value(), "expectedRevision", Long.toString(expectedRevision)), caller)
                .thenCompose(scope -> {
                    revokeArtifact(scope, id);
                    return delegate.get().delete(id, expectedRevision, caller);
                });
    }

    /**
     * Checks whether {@code id} has been revoked in {@code scope}.
     *
     * @param scope authenticated store scope
     * @param id artifact identifier
     * @return {@code true} if revoked
     */
    public boolean isRevoked(StoreScope scope, ArtifactId id) {
        Set<ArtifactId> set = revokedArtifacts.get(ScopeChecks.partitionDigest(scope));
        return set != null && set.contains(id);
    }

    /**
     * Returns whether an external {@link Artifacts} provider is configured.
     *
     * @return {@code true} if configured
     */
    public boolean isEnabled() {
        return delegate.isPresent();
    }

    /**
     * Streams, verifies exact byte length and SHA-256 digest before exposing a single byte,
     * closes the raw upstream stream, and returns a revocation-aware stream.
     *
     * @param scope store scope
     * @param id artifact identifier
     * @param expected expected blob metadata
     * @param rawStream upstream stream to read and close
     * @param traceId safe correlation identifier
     * @return verified revocation-aware {@link InputStream}
     */
    private InputStream verifyAndWrap(
            StoreScope scope,
            ArtifactId id,
            Blob expected,
            InputStream rawStream,
            String traceId) {
        if (rawStream == null) {
            throw ScopeChecks.exception("NOT_FOUND", "Artifact stream unavailable", false, traceId);
        }
        byte[] verifiedBytes;
        try (InputStream in = rawStream) {
            if (expected.length() > MAX_VERIFY_BUFFER_BYTES) {
                throw ScopeChecks.exception("LIMIT", "Artifact exceeds verification buffer limit", false, traceId);
            }
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(expected.length(), 65_536));
            byte[] buf = new byte[8_192];
            long total = 0L;
            int read;
            while ((read = in.read(buf)) >= 0) {
                total += read;
                if (total > expected.length()) {
                    throw ScopeChecks.exception("STORE_CORRUPT", "Artifact byte length exceeds declared blob length", false, traceId);
                }
                md.update(buf, 0, read);
                out.write(buf, 0, read);
            }
            if (total != expected.length()) {
                throw ScopeChecks.exception("STORE_CORRUPT", "Artifact byte length does not match declared blob length", false, traceId);
            }
            String actualDigest = HEX.formatHex(md.digest());
            if (!actualDigest.equals(expected.digest())) {
                throw ScopeChecks.exception("STORE_CORRUPT", "Artifact SHA-256 digest mismatch", false, traceId);
            }
            verifiedBytes = out.toByteArray();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        } catch (IOException e) {
            throw ScopeChecks.exception("IO", "Failed reading artifact stream during verification", false, traceId);
        }

        if (isRevoked(scope, id)) {
            throw ScopeChecks.exception("GONE", "Artifact revoked before disclosure", false, traceId);
        }
        String streamKey = streamKey(scope, id);
        RevocableStream rs = new RevocableStream(new ByteArrayInputStream(verifiedBytes), () -> isRevoked(scope, id));
        CopyOnWriteArrayList<RevocableStream> list =
                openStreams.computeIfAbsent(streamKey, k -> new CopyOnWriteArrayList<>());
        list.add(rs);
        rs.setOnClose(() -> list.remove(rs));
        if (isRevoked(scope, id)) {
            rs.revoke();
            throw ScopeChecks.exception("GONE", "Artifact revoked before disclosure", false, traceId);
        }
        return rs;
    }

    /**
     * Marks an artifact revoked and immediately closes all active readers.
     *
     * @param scope store scope
     * @param id artifact identifier
     */
    private void revokeArtifact(StoreScope scope, ArtifactId id) {
        revokedArtifacts.computeIfAbsent(ScopeChecks.partitionDigest(scope), k -> ConcurrentHashMap.newKeySet()).add(id);
        CopyOnWriteArrayList<RevocableStream> list = openStreams.remove(streamKey(scope, id));
        if (list != null) {
            for (RevocableStream rs : list) {
                rs.revoke();
            }
        }
    }

    /**
     * Builds the active-stream map key for an artifact within a partition.
     *
     * @param scope store scope
     * @param id artifact identifier
     * @return composite key
     */
    private static String streamKey(StoreScope scope, ArtifactId id) {
        return ScopeChecks.partitionDigest(scope) + ":" + id.value();
    }

    /** Verified input stream that checks live revocation before each read and closes immediately when revoked. */
    private static final class RevocableStream extends InputStream {
        private final InputStream delegate;
        private final java.util.function.BooleanSupplier revokedCheck;
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private volatile boolean revoked;
        private volatile Runnable onClose = () -> {};

        /**
         * Wraps {@code delegate} with live revocation enforcement.
         *
         * @param delegate verified byte stream
         * @param revokedCheck live revocation check
         */
        private RevocableStream(InputStream delegate, java.util.function.BooleanSupplier revokedCheck) {
            this.delegate = delegate;
            this.revokedCheck = revokedCheck;
        }

        /**
         * Sets the cleanup callback invoked once upon stream closure.
         *
         * @param onClose cleanup callback
         */
        private void setOnClose(Runnable onClose) {
            this.onClose = onClose;
        }

        /** Marks this stream revoked and closes the underlying stream. */
        private void revoke() {
            this.revoked = true;
            try {
                close();
            } catch (IOException ignored) {
                // ByteArrayInputStream close does not fail.
            }
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public int read() throws IOException {
            ensureReadable();
            return delegate.read();
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            ensureReadable();
            return delegate.read(b, off, len);
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public void close() throws IOException {
            if (closed.compareAndSet(false, true)) {
                try {
                    delegate.close();
                } finally {
                    onClose.run();
                }
            }
        }

        /**
         * Fails closed with an {@link IOException} if the artifact has been revoked or stream closed.
         *
         * @throws IOException if revoked or closed
         */
        private void ensureReadable() throws IOException {
            if (revoked || revokedCheck.getAsBoolean()) {
                revoke();
                throw new IOException("Artifact access revoked");
            }
            if (closed.get()) {
                throw new IOException("Artifact stream is closed");
            }
        }
    }
}
