package io.github.izuloom.korda.skills.internal;

import io.github.izuloom.korda.skills.Activation;
import io.github.izuloom.korda.skills.Manifest;
import io.github.izuloom.korda.skills.ResolvedSkill;
import io.github.izuloom.korda.skills.Scope;
import io.github.izuloom.korda.skills.SkillCatalog;
import io.github.izuloom.korda.skills.SkillError;
import io.github.izuloom.korda.skills.SkillException;
import io.github.izuloom.korda.skills.SkillFile;
import io.github.izuloom.korda.skills.SkillHeader;
import io.github.izuloom.korda.skills.SkillId;
import io.github.izuloom.korda.skills.SkillOperation;
import io.github.izuloom.korda.skills.SkillSource;
import io.github.izuloom.korda.skills.TrustPolicy;
import io.github.izuloom.korda.skills.Verification;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/**
 * Thread-safe default {@link SkillCatalog} implementation managing per-scope atomic revisions,
 * issuer-bound activation identity tables, reauthorization at delivery, and close-once owned I/O.
 */
public final class Catalog implements SkillCatalog {
    private static final int NONCE_BYTES = 32;

    private static final Comparator<SkillHeader> HEADER_ORDER = Comparator
            .comparing((SkillHeader h) -> h.id().origin())
            .thenComparing(h -> h.id().name())
            .thenComparing(h -> h.id().version());

    private final SkillSource source;
    private final TrustPolicy trust;
    private final Executor io;
    private final byte[] issuerNonce;
    private final SnapshotReader reader;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final ConcurrentHashMap<EntryKey, EntryState> entries = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<IdentityKey, LiveActivation> liveActivations = new ConcurrentHashMap<>();

    /**
     * Composite key scoping activation revisions per {@code (namespace, subject, id)}.
     *
     * @param namespace authenticated authority namespace
     * @param subject authenticated subject identifier
     * @param id skill package identity
     */
    private record EntryKey(String namespace, String subject, SkillId id) {}

    /**
     * Immutable snapshot of an entry's current revision and active flag.
     *
     * @param revision current per-scope revision
     * @param active whether the entry is currently active for the queried digest
     */
    private record StateSnapshot(long revision, boolean active) {}

    /**
     * Mutable per-{@code (namespace, subject, id)} state guarded by its own monitor lock.
     */
    private static final class EntryState {
        private long revision;
        private boolean active;
        private String digest;
        private Manifest manifest;
        private long grantRevision;
        private Activation currentActivation;

        /** Initializes an inactive entry at revision zero. */
        EntryState() {
            this.revision = 0L;
            this.active = false;
        }
    }

    /**
     * Reference-identity key wrapping an issued {@link Activation} so reconstructed records with
     * equal fields cannot match a live catalog handle.
     */
    private static final class IdentityKey {
        private final Activation target;
        private final int identityHash;

        /**
         * Wraps {@code target} using {@link System#identityHashCode(Object)} and {@code ==}.
         *
         * @param target activation reference
         */
        IdentityKey(Activation target) {
            this.target = target;
            this.identityHash = System.identityHashCode(target);
        }

        /**
         * Returns the identity hash code of the wrapped activation.
         *
         * @return identity hash code
         */
        @Override
        public int hashCode() {
            return identityHash;
        }

        /**
         * Compares two keys strictly by reference identity of the wrapped {@link Activation}.
         *
         * @param obj object to compare
         * @return {@code true} only when both keys wrap the exact same {@link Activation} instance
         */
        @Override
        public boolean equals(Object obj) {
            return obj instanceof IdentityKey other && this.target == other.target;
        }
    }

    /**
     * Live activation record binding an issued {@link Activation} to its owning entry, verified
     * manifest, revision, and authenticated scope coordinates.
     *
     * @param entry owning per-scope state entry
     * @param manifest verified immutable manifest active under this handle
     * @param revision exact activation revision at issuance
     * @param namespace authenticated namespace bound at activation
     * @param subject authenticated subject bound at activation
     * @param grantRevision grant revision bound at activation
     * @param scopeDigest issuer-bound scope digest
     */
    private record LiveActivation(
            EntryState entry,
            Manifest manifest,
            long revision,
            String namespace,
            String subject,
            long grantRevision,
            String scopeDigest) {}

    /**
     * Constructs an open {@code Catalog} borrowing {@code source}, {@code trust}, and {@code io},
     * initialized with a fresh unpredictable 256-bit issuer nonce.
     *
     * @param source borrowed host-supplied skill snapshot source
     * @param trust borrowed host-supplied trust policy
     * @param io borrowed host-supplied executor for blocking source operations
     */
    public Catalog(SkillSource source, TrustPolicy trust, Executor io) {
        this.source = Objects.requireNonNull(source, "source");
        this.trust = Objects.requireNonNull(trust, "trust");
        this.io = Objects.requireNonNull(io, "io");
        this.issuerNonce = new byte[NONCE_BYTES];
        new SecureRandom().nextBytes(this.issuerNonce);
        this.reader = new SnapshotReader();
    }

    /**
     * Discovers authorized skill headers for {@code scope} without reading instruction bodies.
     *
     * @param scope authenticated caller scope
     * @return stage completing with sorted immutable headers
     */
    @Override
    public CompletionStage<List<SkillHeader>> discover(Scope scope) {
        Objects.requireNonNull(scope, "scope");
        return submitAsync(null, handle -> {
            List<Manifest> manifests = listManifests(scope, handle);
            List<SkillHeader> headers = new ArrayList<>();
            for (Manifest manifest : manifests) {
                ensureOpen(manifest.id(), handle);
                if (!trustPermitsSilent(manifest, scope, SkillOperation.DISCOVER)) {
                    continue;
                }
                PackageVerifier.validateManifest(manifest);
                FrontMatter.ParsedHeader parsed = reader.readFrontMatter(source, manifest, scope, handle);
                StateSnapshot snap = snapshotState(scope, manifest.id(), manifest.digest());
                headers.add(new SkillHeader(
                        manifest.id(),
                        manifest.digest(),
                        parsed.description(),
                        parsed.compatibility(),
                        parsed.metadata(),
                        snap.revision(),
                        snap.active()));
            }
            headers.sort(HEADER_ORDER);
            return List.copyOf(headers);
        });
    }

    /**
     * Inspects one skill header, reporting {@link SkillError#NOT_FOUND} when absent or forbidden.
     *
     * @param id skill identity to inspect
     * @param scope authenticated caller scope
     * @return stage completing with the skill header
     */
    @Override
    public CompletionStage<SkillHeader> inspect(SkillId id, Scope scope) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(scope, "scope");
        return submitAsync(id, handle -> {
            Manifest manifest = findManifest(id, scope, handle);
            if (manifest == null || !trustPermitsSilent(manifest, scope, SkillOperation.INSPECT)) {
                throw notFound(id);
            }
            PackageVerifier.validateManifest(manifest);
            FrontMatter.ParsedHeader parsed = reader.readFrontMatter(source, manifest, scope, handle);
            StateSnapshot snap = snapshotState(scope, manifest.id(), manifest.digest());
            return new SkillHeader(
                    manifest.id(),
                    manifest.digest(),
                    parsed.description(),
                    parsed.compatibility(),
                    parsed.metadata(),
                    snap.revision(),
                    snap.active());
        });
    }

    /**
     * Streams and verifies all pinned bytes of {@code id}.
     *
     * @param id skill identity to verify
     * @param scope authenticated caller scope
     * @return stage completing with the verification receipt
     */
    @Override
    public CompletionStage<Verification> verify(SkillId id, Scope scope) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(scope, "scope");
        return submitAsync(id, handle -> {
            Manifest manifest = findManifest(id, scope, handle);
            if (manifest == null) {
                throw notFound(id);
            }
            requireTrusted(manifest, scope, SkillOperation.VERIFY);
            return PackageVerifier.verifyPackage(source, manifest, scope, reader, handle).verification();
        });
    }

    /**
     * Resolves and verifies {@code id} pinned to the exact expected {@code digest}.
     *
     * @param id skill identity to resolve
     * @param digest expected 64-character lowercase SHA-256 manifest digest
     * @param scope authenticated caller scope
     * @return stage completing with the resolved skill snapshot
     */
    @Override
    public CompletionStage<ResolvedSkill> resolve(SkillId id, String digest, Scope scope) {
        Objects.requireNonNull(id, "id");
        SkillValidation.requireSha256Hex(digest, "digest");
        Objects.requireNonNull(scope, "scope");
        return submitAsync(id, handle -> {
            Manifest manifest = findManifest(id, scope, handle);
            if (manifest == null) {
                throw notFound(id);
            }
            requireTrusted(manifest, scope, SkillOperation.RESOLVE);
            if (!manifest.digest().equals(digest)) {
                throw new SkillException(
                        SkillError.DIGEST_CHANGED,
                        SkillValidation.safeDiagnostic(SkillError.DIGEST_CHANGED, id, "Manifest digest changed"));
            }
            PackageVerifier.VerifiedPackage verified = PackageVerifier.verifyPackage(source, manifest, scope, reader, handle);
            StateSnapshot snap = snapshotState(scope, manifest.id(), manifest.digest());
            SkillHeader header = new SkillHeader(
                    manifest.id(),
                    manifest.digest(),
                    verified.header().description(),
                    verified.header().compatibility(),
                    verified.header().metadata(),
                    snap.revision(),
                    snap.active());
            return new ResolvedSkill(header, manifest.requiredPermissions(), verified.verification());
        });
    }

    /**
     * Re-verifies {@code skill} against the live source and atomically increments the per-scope
     * revision from {@code expectedRevision} to {@code expectedRevision + 1}.
     *
     * @param skill resolved skill snapshot
     * @param expectedRevision expected current revision
     * @param scope authenticated caller scope
     * @return stage completing with an issuer-bound {@link Activation}
     */
    @Override
    public CompletionStage<Activation> activate(ResolvedSkill skill, long expectedRevision, Scope scope) {
        Objects.requireNonNull(skill, "skill");
        SkillValidation.requireNonNegative(expectedRevision, "expectedRevision");
        Objects.requireNonNull(scope, "scope");
        SkillId id = skill.header().id();
        return submitAsync(id, handle -> {
            Manifest manifest = findManifest(id, scope, handle);
            if (manifest == null) {
                throw notFound(id);
            }
            if (!manifest.digest().equals(skill.header().digest())
                    || !manifest.digest().equals(skill.verification().digest())) {
                throw new SkillException(
                        SkillError.DIGEST_CHANGED,
                        SkillValidation.safeDiagnostic(SkillError.DIGEST_CHANGED, id, "Resolved digest does not match live manifest"));
            }
            requireTrusted(manifest, scope, SkillOperation.ACTIVATE);
            requireScopePermissions(manifest, scope);

            PackageVerifier.VerifiedPackage verified = PackageVerifier.verifyPackage(source, manifest, scope, reader, handle);
            if (!manifest.compatibility().equals(verified.header().compatibility())) {
                throw new SkillException(
                        SkillError.INCOMPATIBLE,
                        SkillValidation.safeDiagnostic(SkillError.INCOMPATIBLE, id, "Header compatibility does not match manifest"));
            }
            requireTrusted(manifest, scope, SkillOperation.ACTIVATE);

            String scopeDigest = SkillValidation.computeScopeDigest(scope, issuerNonce);
            EntryKey key = new EntryKey(scope.namespace(), scope.subject(), id);
            EntryState entry = entries.computeIfAbsent(key, ignored -> new EntryState());

            synchronized (entry) {
                ensureOpen(id, handle);
                if (entry.revision != expectedRevision) {
                    throw new SkillException(
                            SkillError.CONFLICT,
                            SkillValidation.safeDiagnostic(SkillError.CONFLICT, id, "Activation expected revision mismatch"));
                }
                long nextRevision;
                try {
                    nextRevision = Math.addExact(entry.revision, 1L);
                } catch (ArithmeticException overflow) {
                    throw new SkillException(
                            SkillError.LIMIT,
                            SkillValidation.safeDiagnostic(SkillError.LIMIT, id, "Activation revision overflow"));
                }

                Activation previous = entry.currentActivation;
                if (previous != null) {
                    liveActivations.remove(new IdentityKey(previous));
                }

                Activation issued = new Activation(id, manifest.digest(), nextRevision, scopeDigest);
                entry.revision = nextRevision;
                entry.active = true;
                entry.digest = manifest.digest();
                entry.manifest = manifest;
                entry.grantRevision = scope.grantRevision();
                entry.currentActivation = issued;
                liveActivations.put(
                        new IdentityKey(issued),
                        new LiveActivation(entry, manifest, nextRevision, scope.namespace(), scope.subject(), scope.grantRevision(), scopeDigest));
                return issued;
            }
        });
    }

    /**
     * Atomically disables {@code id} at {@code expectedRevision} and immediately revokes any active
     * handle.
     *
     * @param id skill identity to disable
     * @param expectedRevision expected current revision
     * @param scope authenticated caller scope
     * @return stage completing with the incremented revision
     */
    @Override
    public CompletionStage<Long> disable(SkillId id, long expectedRevision, Scope scope) {
        Objects.requireNonNull(id, "id");
        SkillValidation.requireNonNegative(expectedRevision, "expectedRevision");
        Objects.requireNonNull(scope, "scope");
        return submitAsync(id, handle -> {
            EntryKey key = new EntryKey(scope.namespace(), scope.subject(), id);
            Manifest manifest = findManifest(id, scope, handle);
            EntryState existing = entries.get(key);
            if (manifest == null && existing != null) {
                synchronized (existing) {
                    manifest = existing.manifest;
                }
            }
            if (manifest == null) {
                throw notFound(id);
            }
            requireTrusted(manifest, scope, SkillOperation.DISABLE);

            EntryState entry = entries.computeIfAbsent(key, ignored -> new EntryState());
            synchronized (entry) {
                ensureOpen(id, handle);
                if (entry.revision != expectedRevision) {
                    throw new SkillException(
                            SkillError.CONFLICT,
                            SkillValidation.safeDiagnostic(SkillError.CONFLICT, id, "Disable expected revision mismatch"));
                }
                long nextRevision;
                try {
                    nextRevision = Math.addExact(entry.revision, 1L);
                } catch (ArithmeticException overflow) {
                    throw new SkillException(
                            SkillError.LIMIT,
                            SkillValidation.safeDiagnostic(SkillError.LIMIT, id, "Disable revision overflow"));
                }
                Activation previous = entry.currentActivation;
                if (previous != null) {
                    liveActivations.remove(new IdentityKey(previous));
                }
                entry.revision = nextRevision;
                entry.active = false;
                entry.currentActivation = null;
                return nextRevision;
            }
        });
    }

    /**
     * Reads and verifies a declared resource under a live issuer-bound {@code activation},
     * reauthorizing before returning a fresh read-only {@link ByteBuffer}.
     *
     * @param activation live activation reference issued by this catalog
     * @param relativePath canonical relative path declared in the manifest
     * @param scope authenticated caller scope matching the activation grant
     * @return stage completing with a fresh read-only byte buffer
     */
    @Override
    public CompletionStage<ByteBuffer> read(Activation activation, String relativePath, Scope scope) {
        Objects.requireNonNull(activation, "activation");
        SkillValidation.requireCanonicalPath(relativePath);
        Objects.requireNonNull(scope, "scope");
        SkillId id = activation.id();
        return submitAsync(id, handle -> {
            LiveActivation live = verifyLiveHandle(activation, scope, handle);
            SkillFile targetFile = PackageVerifier.findDeclaredFile(live.manifest(), relativePath);
            if (targetFile == null) {
                throw new SkillException(
                        SkillError.DENIED,
                        SkillValidation.safeDiagnostic(SkillError.DENIED, id, "Requested resource is not declared in manifest"));
            }
            requireScopePermissions(live.manifest(), scope);
            requireTrusted(live.manifest(), scope, SkillOperation.READ);

            reader.acquireReadPermit(id);
            try {
                byte[] verifiedBytes = reader.streamAndVerifyEntry(source, live.manifest(), targetFile, scope, handle, true);
                ensureOpen(id, handle);
                requireScopePermissions(live.manifest(), scope);
                requireTrusted(live.manifest(), scope, SkillOperation.READ);

                EntryState entry = live.entry();
                synchronized (entry) {
                    if (closed.get()) {
                        throw closedException(id);
                    }
                    if (handle.isCancelled()) {
                        throw new SkillException(
                                SkillError.IO,
                                SkillValidation.safeDiagnostic(SkillError.IO, id, "Read cancelled before delivery"));
                    }
                    if (!entry.active
                            || entry.currentActivation != activation
                            || entry.revision != live.revision()
                            || entry.grantRevision != scope.grantRevision()) {
                        throw new SkillException(
                                SkillError.DENIED,
                                SkillValidation.safeDiagnostic(SkillError.DENIED, id, "Activation revoked before delivery"));
                    }
                }
                return ByteBuffer.wrap(verifiedBytes).asReadOnlyBuffer();
            } finally {
                reader.releaseReadPermit();
            }
        });
    }

    /**
     * Idempotently closes this catalog, invalidates all live handles, and interrupts/closes owned
     * streams without waiting on or shutting down borrowed host resources.
     */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        liveActivations.clear();
        for (EntryState entry : entries.values()) {
            synchronized (entry) {
                entry.active = false;
                entry.currentActivation = null;
            }
        }
        reader.closeAll();
        entries.clear();
    }

    /**
     * Submits a catalog operation to the borrowed {@code io} executor with cancellation wiring and
     * guaranteed cleanup of owned streams and worker interrupt state.
     *
     * @param id optional skill identity for safe diagnostics
     * @param work operation body producing a result on the I/O executor
     * @param <T> completion value type
     * @return stage completing with the operation outcome
     */
    private <T> CompletionStage<T> submitAsync(SkillId id, Function<SnapshotReader.OperationHandle, T> work) {
        if (closed.get()) {
            return CompletableFuture.failedFuture(closedException(id));
        }
        CompletableFuture<T> future = new CompletableFuture<>();
        SnapshotReader.OperationHandle handle = reader.newOperation();
        future.whenComplete((ignored, error) -> {
            if (future.isCancelled()) {
                handle.cancel();
            }
        });
        try {
            io.execute(() -> {
                if (future.isDone() || handle.isCancelled()) {
                    handle.finish();
                    return;
                }
                handle.bindWorker(Thread.currentThread());
                try {
                    ensureOpen(id, handle);
                    T value = work.apply(handle);
                    if (closed.get()) {
                        future.completeExceptionally(closedException(id));
                    } else if (!handle.isCancelled() && !future.isCancelled()) {
                        future.complete(value);
                    }
                } catch (SkillException e) {
                    if (!future.isCancelled()) {
                        future.completeExceptionally(e);
                    }
                } catch (RuntimeException e) {
                    if (!future.isCancelled()) {
                        future.completeExceptionally(new SkillException(
                                SkillError.IO,
                                SkillValidation.safeDiagnostic(SkillError.IO, id, "Unexpected catalog failure")));
                    }
                } finally {
                    handle.finish();
                }
            });
        } catch (RuntimeException rejected) {
            handle.finish();
            future.completeExceptionally(new SkillException(
                    SkillError.IO,
                    SkillValidation.safeDiagnostic(SkillError.IO, id, "Executor rejected catalog operation")));
        }
        return future;
    }

    /**
     * Verifies that {@code activation} is an authentic issuer-bound live handle matching
     * {@code scope} and active catalog state.
     *
     * @param activation candidate activation handle
     * @param scope authenticated caller scope
     * @param handle active operation handle
     * @return live activation metadata
     */
    private LiveActivation verifyLiveHandle(
            Activation activation,
            Scope scope,
            SnapshotReader.OperationHandle handle) {
        SkillId id = activation.id();
        ensureOpen(id, handle);
        LiveActivation live = liveActivations.get(new IdentityKey(activation));
        if (live == null) {
            throw new SkillException(
                    SkillError.DENIED,
                    SkillValidation.safeDiagnostic(SkillError.DENIED, id, "Unknown, forged, or revoked activation"));
        }
        if (!live.namespace().equals(scope.namespace())
                || !live.subject().equals(scope.subject())
                || live.grantRevision() != scope.grantRevision()) {
            throw new SkillException(
                    SkillError.DENIED,
                    SkillValidation.safeDiagnostic(SkillError.DENIED, id, "Activation scope mismatch"));
        }
        String expectedScopeDigest = SkillValidation.computeScopeDigest(scope, issuerNonce);
        if (!live.scopeDigest().equals(expectedScopeDigest) || !activation.scopeDigest().equals(expectedScopeDigest)) {
            throw new SkillException(
                    SkillError.DENIED,
                    SkillValidation.safeDiagnostic(SkillError.DENIED, id, "Activation scope digest mismatch"));
        }
        EntryState entry = live.entry();
        synchronized (entry) {
            ensureOpen(id, handle);
            if (!entry.active
                    || entry.currentActivation != activation
                    || entry.revision != live.revision()
                    || entry.grantRevision != scope.grantRevision()) {
                throw new SkillException(
                        SkillError.DENIED,
                        SkillValidation.safeDiagnostic(SkillError.DENIED, id, "Activation is no longer active"));
            }
        }
        return live;
    }

    /**
     * Lists manifests from the borrowed {@link SkillSource}, enforcing the 128-package limit,
     * null-safety, and unique skill identities.
     *
     * @param scope authenticated caller scope
     * @param handle active operation handle
     * @return validated non-null list of manifests
     */
    private List<Manifest> listManifests(Scope scope, SnapshotReader.OperationHandle handle) {
        ensureOpen(null, handle);
        List<Manifest> raw;
        try {
            raw = source.list(scope);
        } catch (SkillException e) {
            throw new SkillException(e.code(), SkillValidation.safeDiagnostic(e.code(), null, "Source rejected list"));
        } catch (IOException | RuntimeException e) {
            if (closed.get()) {
                throw closedException(null);
            }
            throw new SkillException(SkillError.IO, SkillValidation.safeDiagnostic(SkillError.IO, null, "Source list I/O failure"));
        }
        if (raw == null) {
            throw new SkillException(SkillError.IO, SkillValidation.safeDiagnostic(SkillError.IO, null, "Source returned null manifest list"));
        }
        if (raw.size() > PackageVerifier.MAX_PACKAGES_PER_DISCOVERY) {
            throw new SkillException(
                    SkillError.LIMIT,
                    SkillValidation.safeDiagnostic(SkillError.LIMIT, null, "Discovery exceeds 128 package limit"));
        }
        List<Manifest> copy = new ArrayList<>(raw.size());
        Set<SkillId> seenIds = new HashSet<>(raw.size());
        for (Manifest m : raw) {
            if (m == null) {
                throw new SkillException(
                        SkillError.MALFORMED,
                        SkillValidation.safeDiagnostic(SkillError.MALFORMED, null, "Source returned null manifest entry"));
            }
            if (!seenIds.add(m.id())) {
                throw new SkillException(
                        SkillError.MALFORMED,
                        SkillValidation.safeDiagnostic(SkillError.MALFORMED, m.id(), "Duplicate skill identity in source listing"));
            }
            copy.add(m);
        }
        return copy;
    }

    /**
     * Finds the manifest matching {@code id} in the current source listing, or {@code null} if
     * absent.
     *
     * @param id target skill identity
     * @param scope authenticated caller scope
     * @param handle active operation handle
     * @return matching manifest or {@code null}
     */
    private Manifest findManifest(SkillId id, Scope scope, SnapshotReader.OperationHandle handle) {
        for (Manifest manifest : listManifests(scope, handle)) {
            if (manifest.id().equals(id)) {
                return manifest;
            }
        }
        return null;
    }

    /**
     * Evaluates {@link TrustPolicy#permits} defensively, treating any thrown exception as denial.
     *
     * @param manifest manifest to authorize
     * @param scope authenticated caller scope
     * @param operation operation being authorized
     * @return {@code true} only when the policy explicitly permits the operation
     */
    private boolean trustPermitsSilent(Manifest manifest, Scope scope, SkillOperation operation) {
        try {
            return trust.permits(manifest, scope, operation);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Enforces {@link TrustPolicy#permits} and throws {@link SkillError#UNTRUSTED} on denial or
     * policy exception.
     *
     * @param manifest manifest to authorize
     * @param scope authenticated caller scope
     * @param operation operation being authorized
     */
    private void requireTrusted(Manifest manifest, Scope scope, SkillOperation operation) {
        if (!trustPermitsSilent(manifest, scope, operation)) {
            throw new SkillException(
                    SkillError.UNTRUSTED,
                    SkillValidation.safeDiagnostic(SkillError.UNTRUSTED, manifest.id(), "Trust policy denied " + operation.name()));
        }
    }

    /**
     * Verifies that {@code scope} contains all permissions required by {@code manifest}.
     *
     * @param manifest manifest declaring required permissions
     * @param scope authenticated caller scope
     */
    private void requireScopePermissions(Manifest manifest, Scope scope) {
        if (!scope.permissions().containsAll(manifest.requiredPermissions())) {
            throw new SkillException(
                    SkillError.DENIED,
                    SkillValidation.safeDiagnostic(SkillError.DENIED, manifest.id(), "Caller scope lacks required permissions"));
        }
    }

    /**
     * Reads a consistent snapshot of the current revision and active status for one skill in a
     * caller scope.
     *
     * @param scope caller scope
     * @param id skill identity
     * @param digest manifest digest being inspected
     * @return current revision and whether this exact digest is active
     */
    private StateSnapshot snapshotState(Scope scope, SkillId id, String digest) {
        EntryState entry = entries.get(new EntryKey(scope.namespace(), scope.subject(), id));
        if (entry == null) {
            return new StateSnapshot(0L, false);
        }
        synchronized (entry) {
            boolean activeForDigest = entry.active && digest.equals(entry.digest);
            return new StateSnapshot(entry.revision, activeForDigest);
        }
    }

    /**
     * Verifies the catalog is open and the operation has not been cancelled.
     *
     * @param id optional skill identity for safe diagnostics
     * @param handle active operation handle
     */
    private void ensureOpen(SkillId id, SnapshotReader.OperationHandle handle) {
        if (closed.get()) {
            throw closedException(id);
        }
        if (handle.isCancelled()) {
            throw new SkillException(SkillError.IO, SkillValidation.safeDiagnostic(SkillError.IO, id, "Operation cancelled"));
        }
    }

    /**
     * Creates a sanitized {@link SkillError#CLOSED} exception.
     *
     * @param id optional skill identity
     * @return sanitized {@link SkillException}
     */
    private static SkillException closedException(SkillId id) {
        return new SkillException(SkillError.CLOSED, SkillValidation.safeDiagnostic(SkillError.CLOSED, id, "Skill catalog is closed"));
    }

    /**
     * Creates a sanitized {@link SkillError#NOT_FOUND} exception.
     *
     * @param id skill identity
     * @return sanitized {@link SkillException}
     */
    private static SkillException notFound(SkillId id) {
        return new SkillException(SkillError.NOT_FOUND, SkillValidation.safeDiagnostic(SkillError.NOT_FOUND, id, "Skill not found"));
    }
}
