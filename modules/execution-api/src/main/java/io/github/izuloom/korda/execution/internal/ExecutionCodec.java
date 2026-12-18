package io.github.izuloom.korda.execution.internal;

import io.github.izuloom.korda.execution.ApprovedPlan;
import io.github.izuloom.korda.execution.ArtifactManifest;
import io.github.izuloom.korda.execution.ArtifactSpec;
import io.github.izuloom.korda.execution.Bound;
import io.github.izuloom.korda.execution.CancelRequest;
import io.github.izuloom.korda.execution.Changed;
import io.github.izuloom.korda.execution.Channel;
import io.github.izuloom.korda.execution.ChannelEnd;
import io.github.izuloom.korda.execution.Cleanup;
import io.github.izuloom.korda.execution.Command;
import io.github.izuloom.korda.execution.Cursor;
import io.github.izuloom.korda.execution.Detail;
import io.github.izuloom.korda.execution.Direction;
import io.github.izuloom.korda.execution.ExecutionEvent;
import io.github.izuloom.korda.execution.ExecutionId;
import io.github.izuloom.korda.execution.ExecutionMode;
import io.github.izuloom.korda.execution.ExecutionReceipt;
import io.github.izuloom.korda.execution.ExecutionSnapshot;
import io.github.izuloom.korda.execution.ExecutionSpec;
import io.github.izuloom.korda.execution.Fault;
import io.github.izuloom.korda.execution.InputMode;
import io.github.izuloom.korda.execution.Observation;
import io.github.izuloom.korda.execution.Outcome;
import io.github.izuloom.korda.execution.OutputAvailable;
import io.github.izuloom.korda.execution.OutputGap;
import io.github.izuloom.korda.execution.OutputPolicy;
import io.github.izuloom.korda.execution.Overflow;
import io.github.izuloom.korda.execution.Phase;
import io.github.izuloom.korda.execution.Problem;
import io.github.izuloom.korda.execution.ProcessView;
import io.github.izuloom.korda.execution.Published;
import io.github.izuloom.korda.execution.Recorded;
import io.github.izuloom.korda.execution.ResourceRequest;
import io.github.izuloom.korda.execution.ResourceSample;
import io.github.izuloom.korda.execution.RuntimeRow;
import io.github.izuloom.korda.execution.Sampled;
import io.github.izuloom.korda.execution.ToolRef;
import io.github.izuloom.korda.execution.TransferSpec;
import io.github.izuloom.korda.workspace.Area;
import io.github.izuloom.korda.workspace.BlobRef;
import io.github.izuloom.korda.workspace.FileRef;
import io.github.izuloom.korda.workspace.TargetRef;
import io.github.izuloom.korda.workspace.WorkspaceRef;
import java.io.ByteArrayOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;

/**
 * Deterministic big-endian binary framing encoder, strict decoder, and SHA-256 digest utility for
 * canonical execution-api specifications, events, receipts, runtime rows, snapshots, artifact
 * manifests, and transfer specifications.
 */
public final class ExecutionCodec {
    /** Domain prefix for canonical {@link ExecutionSpec} framing. */
    public static final String DOMAIN_SPEC = "execution/spec/1";

    /** Domain prefix for canonical {@link ExecutionEvent} framing. */
    public static final String DOMAIN_EVENT = "execution/event/1";

    /** Domain prefix for canonical {@link ExecutionReceipt} framing. */
    public static final String DOMAIN_RECEIPT = "execution/receipt/1";

    /** Domain prefix for canonical {@link RuntimeRow} framing. */
    public static final String DOMAIN_ROW = "execution/row/1";

    /** Domain prefix for canonical {@link ExecutionSnapshot} framing. */
    public static final String DOMAIN_SNAPSHOT = "execution/snapshot/1";

    /** Domain prefix for canonical {@link ArtifactManifest} framing. */
    public static final String DOMAIN_MANIFEST = "execution/manifest/1";

    /** Domain prefix for canonical {@link TransferSpec} framing. */
    public static final String DOMAIN_TRANSFER = "execution/transfer/1";

    private static final HexFormat HEX = HexFormat.of();

    /** Prevents instantiation of this stateless codec utility. */
    private ExecutionCodec() {}

    /**
     * Creates a fresh SHA-256 {@link MessageDigest} instance.
     *
     * @return new SHA-256 message digest
     */
    public static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    /**
     * Computes the raw 32-byte SHA-256 digest of {@code data}.
     *
     * @param data raw input bytes
     * @return 32-byte SHA-256 digest
     */
    public static byte[] sha256(byte[] data) {
        Objects.requireNonNull(data, "data");
        return newSha256().digest(data);
    }

    /**
     * Computes the lowercase 64-character hexadecimal SHA-256 digest of {@code data}.
     *
     * @param data raw input bytes
     * @return 64-character lowercase hex SHA-256 digest
     */
    public static String sha256Hex(byte[] data) {
        return HEX.formatHex(sha256(data));
    }

    /**
     * Formats raw bytes as lowercase hexadecimal text.
     *
     * @param bytes raw bytes
     * @return lowercase hex string
     */
    public static String toHex(byte[] bytes) {
        return HEX.formatHex(bytes);
    }

    /**
     * Encodes an {@link ExecutionSpec} under the {@code execution/spec/1} domain.
     *
     * @param spec validated execution specification
     * @return canonical framed bytes
     */
    public static byte[] encodeSpec(ExecutionSpec spec) {
        Objects.requireNonNull(spec, "spec");
        return encodeSpecComponents(
                spec.executionId(),
                spec.workspace(),
                spec.command(),
                spec.inputs(),
                spec.resources(),
                spec.output(),
                spec.artifacts(),
                spec.mode(),
                spec.queueTimeout(),
                spec.runTimeout());
    }

    /**
     * Encodes validated {@link ExecutionSpec} components under the {@code execution/spec/1} domain.
     *
     * @param executionId execution identifier
     * @param workspace owning workspace reference
     * @param command command invocation
     * @param inputs input file bindings
     * @param resources resource bounds
     * @param output output policy
     * @param artifacts declared artifacts
     * @param mode execution mode
     * @param queueTimeout queue timeout
     * @param runTimeout run timeout
     * @return canonical framed bytes
     */
    public static byte[] encodeSpecComponents(
            ExecutionId executionId,
            WorkspaceRef workspace,
            Command command,
            Map<FileRef, BlobRef> inputs,
            ResourceRequest resources,
            OutputPolicy output,
            List<ArtifactSpec> artifacts,
            ExecutionMode mode,
            Duration queueTimeout,
            Duration runTimeout) {
        Writer w = new Writer();
        w.writeString(DOMAIN_SPEC);
        writeSpecBody(
                w, executionId, workspace, command, inputs, resources, output, artifacts, mode, queueTimeout, runTimeout);
        return w.toByteArray();
    }

    /**
     * Decodes canonical {@code execution/spec/1} bytes into a validated {@link ExecutionSpec}.
     *
     * @param bytes framed bytes
     * @return decoded {@link ExecutionSpec}
     * @throws IllegalArgumentException if domain, framing, map ordering, or record invariants fail
     */
    public static ExecutionSpec decodeSpec(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        if (bytes.length == 0 || bytes.length > Validation.MAX_ENCODED_SPEC_BYTES) {
            throw new IllegalArgumentException("encoded spec length out of bounds");
        }
        Reader r = new Reader(bytes);
        r.requireDomain(DOMAIN_SPEC);
        ExecutionSpec spec = readSpecBody(r);
        r.requireEnd();
        return spec;
    }

    /**
     * Encodes an {@link ExecutionEvent} under the {@code execution/event/1} domain with an empty
     * cursor placeholder so event identity is independent of recipient-scoped cursor tokens.
     *
     * @param event validated execution event
     * @return canonical framed bytes
     */
    public static byte[] encodeEvent(ExecutionEvent event) {
        Objects.requireNonNull(event, "event");
        Writer w = new Writer();
        w.writeString(DOMAIN_EVENT);
        writeEventBody(w, event);
        return w.toByteArray();
    }

    /**
     * Decodes canonical {@code execution/event/1} bytes into a validated {@link ExecutionEvent}.
     *
     * @param bytes framed bytes
     * @return decoded {@link ExecutionEvent} with empty cursor placeholder
     * @throws IllegalArgumentException if domain, framing, unknown detail tag, or invariants fail
     */
    public static ExecutionEvent decodeEvent(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        Reader r = new Reader(bytes);
        r.requireDomain(DOMAIN_EVENT);
        ExecutionEvent event = readEventBody(r);
        r.requireEnd();
        return event;
    }

    /**
     * Encodes an {@link ExecutionReceipt} under the {@code execution/receipt/1} domain.
     *
     * @param receipt validated execution receipt
     * @return canonical framed bytes
     */
    public static byte[] encodeReceipt(ExecutionReceipt receipt) {
        Objects.requireNonNull(receipt, "receipt");
        Writer w = new Writer();
        w.writeString(DOMAIN_RECEIPT);
        writeReceiptBody(w, receipt);
        return w.toByteArray();
    }

    /**
     * Decodes canonical {@code execution/receipt/1} bytes into a validated
     * {@link ExecutionReceipt}.
     *
     * @param bytes framed bytes
     * @return decoded {@link ExecutionReceipt}
     * @throws IllegalArgumentException if domain, framing, ordering, or invariants fail
     */
    public static ExecutionReceipt decodeReceipt(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        Reader r = new Reader(bytes);
        r.requireDomain(DOMAIN_RECEIPT);
        ExecutionReceipt receipt = readReceiptBody(r);
        r.requireEnd();
        return receipt;
    }

    /**
     * Encodes a {@link RuntimeRow} under the {@code execution/row/1} domain.
     *
     * @param row validated runtime row
     * @return canonical framed bytes
     */
    public static byte[] encodeRow(RuntimeRow row) {
        Objects.requireNonNull(row, "row");
        Writer w = new Writer();
        w.writeString(DOMAIN_ROW);
        writeSnapshotBody(w, row.snapshot());
        ExecutionSpec spec = row.spec();
        writeSpecBody(
                w,
                spec.executionId(),
                spec.workspace(),
                spec.command(),
                spec.inputs(),
                spec.resources(),
                spec.output(),
                spec.artifacts(),
                spec.mode(),
                spec.queueTimeout(),
                spec.runTimeout());
        writeApprovedPlanBody(w, row.grant());
        w.writeString(row.owner());
        w.writeI64(row.epoch());
        w.writeInstant(row.leaseUntil());
        w.writeInstant(row.queuedAt());
        w.writeOptionalInstant(row.startedAt());
        w.writeInstant(row.jobDeadline());
        writeOptionalCancelRequest(w, row.stop());
        w.writeOptionalString(row.stopCause());
        w.writeOptionalString(row.creationFingerprint());
        return w.toByteArray();
    }

    /**
     * Decodes canonical {@code execution/row/1} bytes into a validated {@link RuntimeRow}.
     *
     * @param bytes framed bytes
     * @return decoded {@link RuntimeRow}
     * @throws IllegalArgumentException if domain, framing, ordering, or invariants fail
     */
    public static RuntimeRow decodeRow(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        Reader r = new Reader(bytes);
        r.requireDomain(DOMAIN_ROW);
        ExecutionSnapshot snapshot = readSnapshotBody(r);
        ExecutionSpec spec = readSpecBody(r);
        ApprovedPlan grant = readApprovedPlanBody(r);
        String owner = r.readString();
        long epoch = r.readI64();
        Instant leaseUntil = r.readInstant();
        Instant queuedAt = r.readInstant();
        Optional<Instant> startedAt = r.readOptionalInstant();
        Instant jobDeadline = r.readInstant();
        Optional<CancelRequest> stop = readOptionalCancelRequest(r);
        Optional<String> stopCause = r.readOptionalString();
        Optional<String> creationFingerprint = r.readOptionalString();
        r.requireEnd();
        return new RuntimeRow(
                snapshot,
                spec,
                grant,
                owner,
                epoch,
                leaseUntil,
                queuedAt,
                startedAt,
                jobDeadline,
                stop,
                stopCause,
                creationFingerprint);
    }

    /**
     * Encodes an {@link ExecutionSnapshot} under the {@code execution/snapshot/1} domain with an
     * empty cursor placeholder.
     *
     * @param snapshot validated snapshot
     * @return canonical framed bytes
     */
    public static byte[] encodeSnapshot(ExecutionSnapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        Writer w = new Writer();
        w.writeString(DOMAIN_SNAPSHOT);
        writeSnapshotBody(w, snapshot);
        return w.toByteArray();
    }

    /**
     * Decodes canonical {@code execution/snapshot/1} bytes into a validated
     * {@link ExecutionSnapshot}.
     *
     * @param bytes framed bytes
     * @return decoded {@link ExecutionSnapshot}
     * @throws IllegalArgumentException if domain, framing, or invariants fail
     */
    public static ExecutionSnapshot decodeSnapshot(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        Reader r = new Reader(bytes);
        r.requireDomain(DOMAIN_SNAPSHOT);
        ExecutionSnapshot snapshot = readSnapshotBody(r);
        r.requireEnd();
        return snapshot;
    }

    /**
     * Encodes an {@link ArtifactManifest} under the {@code execution/manifest/1} domain.
     *
     * @param manifest validated artifact manifest
     * @return canonical framed bytes
     */
    public static byte[] encodeManifest(ArtifactManifest manifest) {
        Objects.requireNonNull(manifest, "manifest");
        Writer w = new Writer();
        w.writeString(DOMAIN_MANIFEST);
        writeManifestBody(w, manifest);
        return w.toByteArray();
    }

    /**
     * Decodes canonical {@code execution/manifest/1} bytes into a validated
     * {@link ArtifactManifest}.
     *
     * @param bytes framed bytes
     * @return decoded {@link ArtifactManifest}
     * @throws IllegalArgumentException if domain, framing, or invariants fail
     */
    public static ArtifactManifest decodeManifest(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        Reader r = new Reader(bytes);
        r.requireDomain(DOMAIN_MANIFEST);
        ArtifactManifest manifest = readManifestBody(r);
        r.requireEnd();
        return manifest;
    }

    /**
     * Encodes a {@link TransferSpec} under the {@code execution/transfer/1} domain.
     *
     * @param spec validated transfer specification
     * @return canonical framed bytes
     */
    public static byte[] encodeTransfer(TransferSpec spec) {
        Objects.requireNonNull(spec, "spec");
        Writer w = new Writer();
        w.writeString(DOMAIN_TRANSFER);
        w.writeWorkspaceRef(spec.workspace());
        w.writeEnum(spec.direction());
        w.writeFileRef(spec.file());
        w.writeBlobRef(spec.blob());
        w.writeInstant(spec.expiresAt());
        return w.toByteArray();
    }

    /**
     * Decodes canonical {@code execution/transfer/1} bytes into a validated {@link TransferSpec}.
     *
     * @param bytes framed bytes
     * @return decoded {@link TransferSpec}
     * @throws IllegalArgumentException if domain, framing, or invariants fail
     */
    public static TransferSpec decodeTransfer(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        Reader r = new Reader(bytes);
        r.requireDomain(DOMAIN_TRANSFER);
        WorkspaceRef workspace = r.readWorkspaceRef();
        Direction direction = r.readEnum(Direction.class);
        FileRef file = r.readFileRef();
        BlobRef blob = r.readBlobRef();
        Instant expiresAt = r.readInstant();
        r.requireEnd();
        return new TransferSpec(workspace, direction, file, blob, expiresAt);
    }

    /** Writes an {@link ExecutionSpec} body in declaration order without leading domain. */
    private static void writeSpecBody(
            Writer w,
            ExecutionId executionId,
            WorkspaceRef workspace,
            Command command,
            Map<FileRef, BlobRef> inputs,
            ResourceRequest resources,
            OutputPolicy output,
            List<ArtifactSpec> artifacts,
            ExecutionMode mode,
            Duration queueTimeout,
            Duration runTimeout) {
        w.writeString(executionId.value());
        w.writeWorkspaceRef(workspace);
        writeCommandBody(w, command);
        writeSortedFileBlobMap(w, inputs);
        writeResourceRequestBody(w, resources);
        w.writeI64(output.bytesPerChannel());
        w.writeEnum(output.overflow());
        w.writeU32(artifacts.size());
        for (ArtifactSpec a : artifacts) {
            w.writeString(a.name());
            w.writeFileRef(a.source());
            w.writeString(a.mediaType());
            w.writeI64(a.maxBytes());
            w.writeBool(a.required());
        }
        w.writeEnum(mode);
        w.writeDuration(queueTimeout);
        w.writeDuration(runTimeout);
    }

    /** Reads an {@link ExecutionSpec} body from {@code r}. */
    private static ExecutionSpec readSpecBody(Reader r) {
        ExecutionId id = new ExecutionId(r.readString());
        WorkspaceRef workspace = r.readWorkspaceRef();
        Command command = readCommandBody(r);
        Map<FileRef, BlobRef> inputs = readSortedFileBlobMap(r);
        ResourceRequest resources = readResourceRequestBody(r);
        OutputPolicy output = new OutputPolicy(r.readI64(), r.readEnum(Overflow.class));
        int artifactCount = r.readU32Bounded(0, Validation.MAX_ARTIFACTS);
        List<ArtifactSpec> artifacts = new ArrayList<>(artifactCount);
        for (int i = 0; i < artifactCount; i++) {
            artifacts.add(new ArtifactSpec(
                    r.readString(), r.readFileRef(), r.readString(), r.readI64(), r.readBool()));
        }
        ExecutionMode mode = r.readEnum(ExecutionMode.class);
        Duration queueTimeout = r.readDuration();
        Duration runTimeout = r.readDuration();
        return new ExecutionSpec(
                id, workspace, command, inputs, resources, output, artifacts, mode, queueTimeout, runTimeout);
    }

    /** Writes a {@link Command} body in declaration order. */
    private static void writeCommandBody(Writer w, Command command) {
        w.writeString(command.tool().toolId());
        w.writeString(command.tool().digest());
        w.writeU32(command.argv().size());
        for (String arg : command.argv()) {
            w.writeString(arg);
        }
        w.writeFileRef(command.cwd());
        writeSortedStringMap(w, command.environmentRefs());
        w.writeEnum(command.stdin());
        if (command.script().isPresent()) {
            w.writeBool(true);
            w.writeBlobRef(command.script().get());
        } else {
            w.writeBool(false);
        }
    }

    /** Reads a {@link Command} body from {@code r}. */
    private static Command readCommandBody(Reader r) {
        ToolRef tool = new ToolRef(r.readString(), r.readString());
        int argvCount = r.readU32Bounded(0, Validation.MAX_ARGV_COUNT);
        List<String> argv = new ArrayList<>(argvCount);
        for (int i = 0; i < argvCount; i++) {
            argv.add(r.readString());
        }
        FileRef cwd = r.readFileRef();
        Map<String, String> env = readSortedStringMap(r, Validation.MAX_ENV_ENTRIES);
        InputMode stdin = r.readEnum(InputMode.class);
        Optional<BlobRef> script = r.readBool() ? Optional.of(r.readBlobRef()) : Optional.empty();
        return new Command(tool, argv, cwd, env, stdin, script);
    }

    /** Writes a {@link ResourceRequest} body in declaration order. */
    private static void writeResourceRequestBody(Writer w, ResourceRequest rr) {
        writeOptionalBound(w, rr.cpuQuota());
        writeOptionalBound(w, rr.memoryBytes());
        writeOptionalBound(w, rr.gpuSelector());
        writeOptionalBound(w, rr.pids());
        writeOptionalBound(w, rr.diskBytes());
        writeOptionalBound(w, rr.networkPolicy());
        writeOptionalBound(w, rr.vramBytes());
    }

    /** Reads a {@link ResourceRequest} body from {@code r}. */
    private static ResourceRequest readResourceRequestBody(Reader r) {
        return new ResourceRequest(
                readOptionalBound(r),
                readOptionalBound(r),
                readOptionalBound(r),
                readOptionalBound(r),
                readOptionalBound(r),
                readOptionalBound(r),
                readOptionalBound(r));
    }

    /** Writes an optional {@link Bound}. */
    private static void writeOptionalBound(Writer w, Optional<Bound> bound) {
        if (bound.isPresent()) {
            w.writeBool(true);
            w.writeString(bound.get().value());
            w.writeBool(bound.get().required());
        } else {
            w.writeBool(false);
        }
    }

    /** Reads an optional {@link Bound}. */
    private static Optional<Bound> readOptionalBound(Reader r) {
        if (!r.readBool()) {
            return Optional.empty();
        }
        return Optional.of(new Bound(r.readString(), r.readBool()));
    }

    /** Writes an {@link ApprovedPlan} body in declaration order. */
    private static void writeApprovedPlanBody(Writer w, ApprovedPlan plan) {
        w.writeString(plan.planId());
        w.writeString(plan.specDigest());
        w.writeWorkspaceRef(plan.workspace());
        w.writeString(plan.policyDigest());
        w.writeString(plan.evidenceDigest());
        w.writeString(plan.authorizationRef());
        w.writeInstant(plan.expiresAt());
    }

    /** Reads an {@link ApprovedPlan} body from {@code r}. */
    private static ApprovedPlan readApprovedPlanBody(Reader r) {
        return new ApprovedPlan(
                r.readString(),
                r.readString(),
                r.readWorkspaceRef(),
                r.readString(),
                r.readString(),
                r.readString(),
                r.readInstant());
    }

    /** Writes an optional {@link CancelRequest}. */
    private static void writeOptionalCancelRequest(Writer w, Optional<CancelRequest> req) {
        if (req.isPresent()) {
            w.writeBool(true);
            w.writeString(req.get().reason());
            w.writeDuration(req.get().grace());
        } else {
            w.writeBool(false);
        }
    }

    /** Reads an optional {@link CancelRequest}. */
    private static Optional<CancelRequest> readOptionalCancelRequest(Reader r) {
        if (!r.readBool()) {
            return Optional.empty();
        }
        return Optional.of(new CancelRequest(r.readString(), r.readDuration()));
    }

    /** Writes an {@link ExecutionSnapshot} body with empty internal cursor placeholder. */
    private static void writeSnapshotBody(Writer w, ExecutionSnapshot snapshot) {
        w.writeString(snapshot.id().value());
        w.writeI64(snapshot.revision());
        w.writeEnum(snapshot.phase());
        w.writeEnum(snapshot.observation());
        if (snapshot.process().isPresent()) {
            w.writeBool(true);
            writeProcessViewBody(w, snapshot.process().get());
        } else {
            w.writeBool(false);
        }
        w.writeString("");
        if (snapshot.receipt().isPresent()) {
            w.writeBool(true);
            writeReceiptBody(w, snapshot.receipt().get());
        } else {
            w.writeBool(false);
        }
    }

    /** Reads an {@link ExecutionSnapshot} body from {@code r}. */
    private static ExecutionSnapshot readSnapshotBody(Reader r) {
        ExecutionId id = new ExecutionId(r.readString());
        long revision = r.readI64();
        Phase phase = r.readEnum(Phase.class);
        Observation observation = r.readEnum(Observation.class);
        Optional<ProcessView> process = r.readBool() ? Optional.of(readProcessViewBody(r)) : Optional.empty();
        String cursorPlaceholder = r.readString();
        if (!cursorPlaceholder.isEmpty()) {
            throw new IllegalArgumentException("persisted snapshot cursor placeholder must be empty");
        }
        Optional<ExecutionReceipt> receipt = r.readBool() ? Optional.of(readReceiptBody(r)) : Optional.empty();
        return new ExecutionSnapshot(id, revision, phase, observation, process, new Cursor(""), receipt);
    }

    /** Writes a {@link ProcessView} body in declaration order. */
    private static void writeProcessViewBody(Writer w, ProcessView view) {
        w.writeString(view.processRef());
        w.writeOptionalString(view.parent());
        w.writeInstant(view.startedAt());
        w.writeOptionalLong(view.pid());
        w.writeBool(view.running());
        w.writeOptionalInt(view.exitCode());
        w.writeOptionalInt(view.signal());
    }

    /** Reads a {@link ProcessView} body from {@code r}. */
    private static ProcessView readProcessViewBody(Reader r) {
        return new ProcessView(
                r.readString(),
                r.readOptionalString(),
                r.readInstant(),
                r.readOptionalLong(),
                r.readBool(),
                r.readOptionalInt(),
                r.readOptionalInt());
    }

    /** Writes an {@link ExecutionReceipt} body in declaration order. */
    private static void writeReceiptBody(Writer w, ExecutionReceipt receipt) {
        w.writeString(receipt.receiptId());
        w.writeI64(receipt.revision());
        w.writeString(receipt.executionId().value());
        w.writeString(receipt.specDigest());
        w.writeWorkspaceRef(receipt.workspace());
        w.writeString(receipt.policyDigest());
        w.writeOptionalInstant(receipt.startedAt());
        w.writeInstant(receipt.endedAt());
        w.writeEnum(receipt.outcome());
        w.writeOptionalInt(receipt.exitCode());
        w.writeOptionalInt(receipt.signal());
        writeSortedChannelEndMap(w, receipt.output());
        w.writeU32(receipt.summary().size());
        for (ResourceSample s : receipt.summary()) {
            writeResourceSampleBody(w, s);
        }
        w.writeU32(receipt.artifacts().size());
        for (ArtifactManifest m : receipt.artifacts()) {
            writeManifestBody(w, m);
        }
        w.writeEnum(receipt.cleanup());
        if (receipt.problem().isPresent()) {
            w.writeBool(true);
            writeProblemBody(w, receipt.problem().get());
        } else {
            w.writeBool(false);
        }
        w.writeString(receipt.evidenceDigest());
    }

    /** Reads an {@link ExecutionReceipt} body from {@code r}. */
    private static ExecutionReceipt readReceiptBody(Reader r) {
        String receiptId = r.readString();
        long revision = r.readI64();
        ExecutionId executionId = new ExecutionId(r.readString());
        String specDigest = r.readString();
        WorkspaceRef workspace = r.readWorkspaceRef();
        String policyDigest = r.readString();
        Optional<Instant> startedAt = r.readOptionalInstant();
        Instant endedAt = r.readInstant();
        Outcome outcome = r.readEnum(Outcome.class);
        OptionalInt exitCode = r.readOptionalInt();
        OptionalInt signal = r.readOptionalInt();
        Map<Channel, ChannelEnd> output = readSortedChannelEndMap(r);
        int summaryCount = r.readU32Bounded(0, 65_536);
        List<ResourceSample> summary = new ArrayList<>(summaryCount);
        for (int i = 0; i < summaryCount; i++) {
            summary.add(readResourceSampleBody(r));
        }
        int artifactCount = r.readU32Bounded(0, Validation.MAX_ARTIFACTS);
        List<ArtifactManifest> artifacts = new ArrayList<>(artifactCount);
        for (int i = 0; i < artifactCount; i++) {
            artifacts.add(readManifestBody(r));
        }
        Cleanup cleanup = r.readEnum(Cleanup.class);
        Optional<Problem> problem = r.readBool() ? Optional.of(readProblemBody(r)) : Optional.empty();
        String evidenceDigest = r.readString();
        return new ExecutionReceipt(
                receiptId,
                revision,
                executionId,
                specDigest,
                workspace,
                policyDigest,
                startedAt,
                endedAt,
                outcome,
                exitCode,
                signal,
                output,
                summary,
                artifacts,
                cleanup,
                problem,
                evidenceDigest);
    }

    /** Writes an {@link ArtifactManifest} body in declaration order. */
    private static void writeManifestBody(Writer w, ArtifactManifest m) {
        w.writeString(m.artifactId());
        w.writeI64(m.version());
        w.writeString(m.executionId().value());
        w.writeString(m.name());
        w.writeString(m.mediaType());
        w.writeBlobRef(m.blob());
        w.writeString(m.origin());
        w.writeString(m.authorizationRef());
        w.writeInstant(m.expiresAt());
        w.writeBool(m.available());
    }

    /** Reads an {@link ArtifactManifest} body from {@code r}. */
    private static ArtifactManifest readManifestBody(Reader r) {
        return new ArtifactManifest(
                r.readString(),
                r.readI64(),
                new ExecutionId(r.readString()),
                r.readString(),
                r.readString(),
                r.readBlobRef(),
                r.readString(),
                r.readString(),
                r.readInstant(),
                r.readBool());
    }

    /** Writes a {@link ResourceSample} body in declaration order. */
    private static void writeResourceSampleBody(Writer w, ResourceSample sample) {
        w.writeString(sample.scope());
        w.writeInstant(sample.sampledAt());
        w.writeDuration(sample.interval());
        writeSortedStringLongMap(w, sample.observations());
        w.writeString(sample.source());
        writeSortedStringSet(w, sample.missing());
    }

    /** Reads a {@link ResourceSample} body from {@code r}. */
    private static ResourceSample readResourceSampleBody(Reader r) {
        return new ResourceSample(
                r.readString(),
                r.readInstant(),
                r.readDuration(),
                readSortedStringLongMap(r, Validation.RESOURCE_METRICS.size()),
                r.readString(),
                readSortedStringSet(r, Validation.RESOURCE_METRICS.size()));
    }

    /** Writes a {@link Problem} body in declaration order. */
    private static void writeProblemBody(Writer w, Problem p) {
        w.writeString(p.code());
        w.writeString(p.message());
        w.writeBool(p.retryable());
        if (p.retryAfter().isPresent()) {
            w.writeBool(true);
            w.writeDuration(p.retryAfter().get());
        } else {
            w.writeBool(false);
        }
        w.writeString(p.traceId());
        writeSortedStringMap(w, p.details());
    }

    /** Reads a {@link Problem} body from {@code r}. */
    private static Problem readProblemBody(Reader r) {
        String code = r.readString();
        String message = r.readString();
        boolean retryable = r.readBool();
        Optional<Duration> retryAfter = r.readBool() ? Optional.of(r.readDuration()) : Optional.empty();
        String traceId = r.readString();
        Map<String, String> details = readSortedStringMap(r, Validation.MAX_PROBLEM_DETAILS);
        return new Problem(code, message, retryable, retryAfter, traceId, details);
    }

    /** Writes an {@link ExecutionEvent} body with empty cursor placeholder. */
    private static void writeEventBody(Writer w, ExecutionEvent event) {
        w.writeI64(event.schemaVersion());
        w.writeString(event.executionId().value());
        w.writeI64(event.seq());
        w.writeString(event.eventId());
        w.writeInstant(event.occurredAt());
        w.writeString(event.correlationId());
        w.writeOptionalString(event.causationId());
        w.writeString("");
        writeDetail(w, event.detail());
    }

    /** Reads an {@link ExecutionEvent} body from {@code r}. */
    private static ExecutionEvent readEventBody(Reader r) {
        long schemaVersion = r.readI64();
        if (schemaVersion != 1L) {
            throw new IllegalArgumentException("unsupported event schema version");
        }
        ExecutionId id = new ExecutionId(r.readString());
        long seq = r.readI64();
        String eventId = r.readString();
        Instant occurredAt = r.readInstant();
        String correlationId = r.readString();
        Optional<String> causationId = r.readOptionalString();
        String cursorPlaceholder = r.readString();
        if (!cursorPlaceholder.isEmpty()) {
            throw new IllegalArgumentException("persisted event cursor placeholder must be empty");
        }
        Detail detail = readDetail(r);
        return new ExecutionEvent(
                1, id, seq, eventId, occurredAt, correlationId, causationId, new Cursor(""), detail);
    }

    /** Writes a sealed {@link Detail} variant prefixed by its exact simple record name. */
    private static void writeDetail(Writer w, Detail detail) {
        switch (detail) {
            case Changed c -> {
                w.writeString("Changed");
                w.writeEnum(c.phase());
            }
            case OutputAvailable oa -> {
                w.writeString("OutputAvailable");
                w.writeEnum(oa.channel());
                w.writeI64(oa.from());
                w.writeI64(oa.through());
            }
            case OutputGap og -> {
                w.writeString("OutputGap");
                w.writeEnum(og.channel());
                w.writeI64(og.from());
                w.writeI64(og.through());
            }
            case Sampled s -> {
                w.writeString("Sampled");
                writeResourceSampleBody(w, s.sample());
            }
            case Published p -> {
                w.writeString("Published");
                writeManifestBody(w, p.artifact());
            }
            case Fault f -> {
                w.writeString("Fault");
                writeProblemBody(w, f.problem());
            }
            case Recorded rec -> {
                w.writeString("Recorded");
                writeReceiptBody(w, rec.receipt());
            }
        }
    }

    /** Reads a sealed {@link Detail} variant, rejecting unknown discriminants. */
    private static Detail readDetail(Reader r) {
        String tag = r.readString();
        return switch (tag) {
            case "Changed" -> new Changed(r.readEnum(Phase.class));
            case "OutputAvailable" -> new OutputAvailable(r.readEnum(Channel.class), r.readI64(), r.readI64());
            case "OutputGap" -> new OutputGap(r.readEnum(Channel.class), r.readI64(), r.readI64());
            case "Sampled" -> new Sampled(readResourceSampleBody(r));
            case "Published" -> new Published(readManifestBody(r));
            case "Fault" -> new Fault(readProblemBody(r));
            case "Recorded" -> new Recorded(readReceiptBody(r));
            default -> throw new IllegalArgumentException("unknown Detail discriminant: " + tag);
        };
    }

    /** Writes a {@code Map<FileRef, BlobRef>} sorted by unsigned encoded key bytes. */
    private static void writeSortedFileBlobMap(Writer w, Map<FileRef, BlobRef> map) {
        List<EncodedEntry> entries = new ArrayList<>(map.size());
        for (Map.Entry<FileRef, BlobRef> e : map.entrySet()) {
            Writer kw = new Writer();
            kw.writeFileRef(e.getKey());
            Writer vw = new Writer();
            vw.writeBlobRef(e.getValue());
            entries.add(new EncodedEntry(kw.toByteArray(), vw.toByteArray()));
        }
        entries.sort((a, b) -> Arrays.compareUnsigned(a.key, b.key));
        w.writeU32(entries.size());
        for (EncodedEntry e : entries) {
            w.writeRaw(e.key);
            w.writeRaw(e.value);
        }
    }

    /** Reads a canonically sorted {@code Map<FileRef, BlobRef>}, rejecting unsorted or duplicate keys. */
    private static Map<FileRef, BlobRef> readSortedFileBlobMap(Reader r) {
        int count = r.readU32Bounded(0, Validation.MAX_INPUTS);
        Map<FileRef, BlobRef> out = new LinkedHashMap<>(count);
        byte[] prevKey = null;
        for (int i = 0; i < count; i++) {
            int start = r.position();
            FileRef key = r.readFileRef();
            byte[] keyBytes = r.slice(start, r.position());
            if (prevKey != null && Arrays.compareUnsigned(prevKey, keyBytes) >= 0) {
                throw new IllegalArgumentException("inputs map keys are not strictly sorted or duplicate");
            }
            prevKey = keyBytes;
            BlobRef value = r.readBlobRef();
            out.put(key, value);
        }
        return out;
    }

    /** Writes a {@code Map<String, String>} sorted by unsigned encoded key bytes. */
    private static void writeSortedStringMap(Writer w, Map<String, String> map) {
        List<EncodedEntry> entries = new ArrayList<>(map.size());
        for (Map.Entry<String, String> e : map.entrySet()) {
            Writer kw = new Writer();
            kw.writeString(e.getKey());
            Writer vw = new Writer();
            vw.writeString(e.getValue());
            entries.add(new EncodedEntry(kw.toByteArray(), vw.toByteArray()));
        }
        entries.sort((a, b) -> Arrays.compareUnsigned(a.key, b.key));
        w.writeU32(entries.size());
        for (EncodedEntry e : entries) {
            w.writeRaw(e.key);
            w.writeRaw(e.value);
        }
    }

    /** Reads a canonically sorted {@code Map<String, String>}, rejecting unsorted or duplicate keys. */
    private static Map<String, String> readSortedStringMap(Reader r, int maxCount) {
        int count = r.readU32Bounded(0, maxCount);
        Map<String, String> out = new LinkedHashMap<>(count);
        byte[] prevKey = null;
        for (int i = 0; i < count; i++) {
            int start = r.position();
            String key = r.readString();
            byte[] keyBytes = r.slice(start, r.position());
            if (prevKey != null && Arrays.compareUnsigned(prevKey, keyBytes) >= 0) {
                throw new IllegalArgumentException("string map keys are not strictly sorted or duplicate");
            }
            prevKey = keyBytes;
            out.put(key, r.readString());
        }
        return out;
    }

    /** Writes a {@code Map<String, Long>} sorted by unsigned encoded key bytes. */
    private static void writeSortedStringLongMap(Writer w, Map<String, Long> map) {
        List<EncodedEntry> entries = new ArrayList<>(map.size());
        for (Map.Entry<String, Long> e : map.entrySet()) {
            Writer kw = new Writer();
            kw.writeString(e.getKey());
            Writer vw = new Writer();
            vw.writeI64(e.getValue());
            entries.add(new EncodedEntry(kw.toByteArray(), vw.toByteArray()));
        }
        entries.sort((a, b) -> Arrays.compareUnsigned(a.key, b.key));
        w.writeU32(entries.size());
        for (EncodedEntry e : entries) {
            w.writeRaw(e.key);
            w.writeRaw(e.value);
        }
    }

    /** Reads a canonically sorted {@code Map<String, Long>}, rejecting unsorted or duplicate keys. */
    private static Map<String, Long> readSortedStringLongMap(Reader r, int maxCount) {
        int count = r.readU32Bounded(0, maxCount);
        Map<String, Long> out = new LinkedHashMap<>(count);
        byte[] prevKey = null;
        for (int i = 0; i < count; i++) {
            int start = r.position();
            String key = r.readString();
            byte[] keyBytes = r.slice(start, r.position());
            if (prevKey != null && Arrays.compareUnsigned(prevKey, keyBytes) >= 0) {
                throw new IllegalArgumentException("long map keys are not strictly sorted or duplicate");
            }
            prevKey = keyBytes;
            out.put(key, r.readI64());
        }
        return out;
    }

    /** Writes a {@code Set<String>} in sorted unsigned encoded element order. */
    private static void writeSortedStringSet(Writer w, Set<String> set) {
        List<byte[]> items = new ArrayList<>(set.size());
        for (String item : set) {
            Writer iw = new Writer();
            iw.writeString(item);
            items.add(iw.toByteArray());
        }
        items.sort(Arrays::compareUnsigned);
        w.writeU32(items.size());
        for (byte[] item : items) {
            w.writeRaw(item);
        }
    }

    /** Reads a canonically sorted {@code Set<String>}, rejecting unsorted or duplicate entries. */
    private static Set<String> readSortedStringSet(Reader r, int maxCount) {
        int count = r.readU32Bounded(0, maxCount);
        Set<String> out = new LinkedHashSet<>(count);
        byte[] prev = null;
        for (int i = 0; i < count; i++) {
            int start = r.position();
            String val = r.readString();
            byte[] bytes = r.slice(start, r.position());
            if (prev != null && Arrays.compareUnsigned(prev, bytes) >= 0) {
                throw new IllegalArgumentException("string set elements are not strictly sorted or duplicate");
            }
            prev = bytes;
            out.add(val);
        }
        return out;
    }

    /** Writes a {@code Map<Channel, ChannelEnd>} sorted by unsigned encoded enum key bytes. */
    private static void writeSortedChannelEndMap(Writer w, Map<Channel, ChannelEnd> map) {
        List<EncodedEntry> entries = new ArrayList<>(map.size());
        for (Map.Entry<Channel, ChannelEnd> e : map.entrySet()) {
            Writer kw = new Writer();
            kw.writeEnum(e.getKey());
            Writer vw = new Writer();
            ChannelEnd end = e.getValue();
            vw.writeI64(end.observed());
            vw.writeI64(end.retained());
            vw.writeBool(end.truncated());
            vw.writeBool(end.eof());
            vw.writeString(end.observedDigest());
            vw.writeString(end.retainedDigest());
            entries.add(new EncodedEntry(kw.toByteArray(), vw.toByteArray()));
        }
        entries.sort((a, b) -> Arrays.compareUnsigned(a.key, b.key));
        w.writeU32(entries.size());
        for (EncodedEntry e : entries) {
            w.writeRaw(e.key);
            w.writeRaw(e.value);
        }
    }

    /** Reads a canonically sorted {@code Map<Channel, ChannelEnd>}. */
    private static Map<Channel, ChannelEnd> readSortedChannelEndMap(Reader r) {
        int count = r.readU32Bounded(0, Channel.values().length);
        Map<Channel, ChannelEnd> out = new EnumMap<>(Channel.class);
        byte[] prevKey = null;
        for (int i = 0; i < count; i++) {
            int start = r.position();
            Channel ch = r.readEnum(Channel.class);
            byte[] keyBytes = r.slice(start, r.position());
            if (prevKey != null && Arrays.compareUnsigned(prevKey, keyBytes) >= 0) {
                throw new IllegalArgumentException("channel map keys are not strictly sorted or duplicate");
            }
            prevKey = keyBytes;
            out.put(
                    ch,
                    new ChannelEnd(
                            r.readI64(),
                            r.readI64(),
                            r.readBool(),
                            r.readBool(),
                            r.readString(),
                            r.readString()));
        }
        return out;
    }

    /** Encoded key/value byte pair used for canonical unsigned map sorting. */
    private record EncodedEntry(byte[] key, byte[] value) {}

    /** Big-endian binary framing writer. */
    private static final class Writer {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream(512);

        /** Creates an empty writer buffer. */
        private Writer() {}

        /** Appends an unsigned 32-bit big-endian integer. */
        private void writeU32(int value) {
            if (value < 0) {
                throw new IllegalArgumentException("u32 cannot be negative");
            }
            out.write((value >>> 24) & 0xFF);
            out.write((value >>> 16) & 0xFF);
            out.write((value >>> 8) & 0xFF);
            out.write(value & 0xFF);
        }

        /** Appends a signed 64-bit big-endian integer. */
        private void writeI64(long value) {
            out.write((int) ((value >>> 56) & 0xFF));
            out.write((int) ((value >>> 48) & 0xFF));
            out.write((int) ((value >>> 40) & 0xFF));
            out.write((int) ((value >>> 32) & 0xFF));
            out.write((int) ((value >>> 24) & 0xFF));
            out.write((int) ((value >>> 16) & 0xFF));
            out.write((int) ((value >>> 8) & 0xFF));
            out.write((int) (value & 0xFF));
        }

        /** Appends a single boolean presence byte ({@code 0x00} or {@code 0x01}). */
        private void writeBool(boolean value) {
            out.write(value ? 1 : 0);
        }

        /** Appends a length-prefixed strict UTF-8 string. */
        private void writeString(String value) {
            byte[] utf8 = Validation.encodeStrictUtf8(value, "string");
            writeU32(utf8.length);
            out.write(utf8, 0, utf8.length);
        }

        /** Appends an enum constant's exact name as a framed string. */
        private void writeEnum(Enum<?> value) {
            writeString(value.name());
        }

        /** Appends a whole-millisecond UTC instant as signed epoch milliseconds. */
        private void writeInstant(Instant value) {
            writeI64(value.toEpochMilli());
        }

        /** Appends a whole-millisecond duration as signed milliseconds. */
        private void writeDuration(Duration value) {
            writeI64(value.toMillis());
        }

        /** Appends an optional string with 0/1 presence byte. */
        private void writeOptionalString(Optional<String> value) {
            if (value.isPresent()) {
                writeBool(true);
                writeString(value.get());
            } else {
                writeBool(false);
            }
        }

        /** Appends an optional instant with 0/1 presence byte. */
        private void writeOptionalInstant(Optional<Instant> value) {
            if (value.isPresent()) {
                writeBool(true);
                writeInstant(value.get());
            } else {
                writeBool(false);
            }
        }

        /** Appends an optional int as 0/1 plus signed i64. */
        private void writeOptionalInt(OptionalInt value) {
            if (value.isPresent()) {
                writeBool(true);
                writeI64(value.getAsInt());
            } else {
                writeBool(false);
            }
        }

        /** Appends an optional long as 0/1 plus signed i64. */
        private void writeOptionalLong(OptionalLong value) {
            if (value.isPresent()) {
                writeBool(true);
                writeI64(value.getAsLong());
            } else {
                writeBool(false);
            }
        }

        /** Appends a {@link TargetRef} in declaration order. */
        private void writeTargetRef(TargetRef target) {
            writeString(target.deviceId());
            writeString(target.applicationId());
            writeString(target.instanceId());
        }

        /** Appends a {@link WorkspaceRef} in declaration order. */
        private void writeWorkspaceRef(WorkspaceRef ws) {
            writeTargetRef(ws.target());
            writeString(ws.workspaceId());
            writeI64(ws.generation());
        }

        /** Appends a {@link FileRef} in declaration order. */
        private void writeFileRef(FileRef file) {
            writeWorkspaceRef(file.workspace());
            writeString(file.area().name());
            writeU32(file.segments().size());
            for (String seg : file.segments()) {
                writeString(seg);
            }
        }

        /** Appends a {@link BlobRef} in declaration order. */
        private void writeBlobRef(BlobRef blob) {
            writeString(blob.algorithm());
            writeString(blob.digest());
            writeI64(blob.length());
        }

        /** Appends pre-encoded raw bytes verbatim. */
        private void writeRaw(byte[] bytes) {
            out.write(bytes, 0, bytes.length);
        }

        /** Returns the accumulated framed byte array. */
        private byte[] toByteArray() {
            return out.toByteArray();
        }
    }

    /** Strict big-endian binary framing reader rejecting truncation, bad tags, and trailing bytes. */
    private static final class Reader {
        private final byte[] buf;
        private int pos;

        /** Creates a reader over {@code buf}. */
        private Reader(byte[] buf) {
            this.buf = buf;
            this.pos = 0;
        }

        /** Returns the current byte offset. */
        private int position() {
            return pos;
        }

        /** Copies the byte range {@code [start, end)} from the input buffer. */
        private byte[] slice(int start, int end) {
            return Arrays.copyOfRange(buf, start, end);
        }

        /** Ensures at least {@code n} unread bytes remain. */
        private void requireAvailable(int n) {
            if (n < 0 || pos + n > buf.length) {
                throw new IllegalArgumentException("unexpected end of framed payload");
            }
        }

        /** Reads a leading domain string and verifies exact equality with {@code expected}. */
        private void requireDomain(String expected) {
            String domain = readString();
            if (!expected.equals(domain)) {
                throw new IllegalArgumentException("unexpected framing domain");
            }
        }

        /** Ensures no trailing unread bytes remain. */
        private void requireEnd() {
            if (pos != buf.length) {
                throw new IllegalArgumentException("trailing bytes in framed payload");
            }
        }

        /** Reads an unsigned 32-bit big-endian integer fitting in nonnegative Java {@code int}. */
        private int readU32() {
            requireAvailable(4);
            int val = ((buf[pos] & 0xFF) << 24)
                    | ((buf[pos + 1] & 0xFF) << 16)
                    | ((buf[pos + 2] & 0xFF) << 8)
                    | (buf[pos + 3] & 0xFF);
            pos += 4;
            if (val < 0) {
                throw new IllegalArgumentException("u32 exceeds signed int bound");
            }
            return val;
        }

        /** Reads a u32 and verifies it falls within {@code [min, max]}. */
        private int readU32Bounded(int min, int max) {
            int val = readU32();
            if (val < min || val > max) {
                throw new IllegalArgumentException("count out of bounds: " + val);
            }
            return val;
        }

        /** Reads a signed 64-bit big-endian integer. */
        private long readI64() {
            requireAvailable(8);
            long val = ((long) (buf[pos] & 0xFF) << 56)
                    | ((long) (buf[pos + 1] & 0xFF) << 48)
                    | ((long) (buf[pos + 2] & 0xFF) << 40)
                    | ((long) (buf[pos + 3] & 0xFF) << 32)
                    | ((long) (buf[pos + 4] & 0xFF) << 24)
                    | ((long) (buf[pos + 5] & 0xFF) << 16)
                    | ((long) (buf[pos + 6] & 0xFF) << 8)
                    | ((long) (buf[pos + 7] & 0xFF));
            pos += 8;
            return val;
        }

        /** Reads a strict 0/1 boolean byte. */
        private boolean readBool() {
            requireAvailable(1);
            byte b = buf[pos++];
            if (b == 0) {
                return false;
            }
            if (b == 1) {
                return true;
            }
            throw new IllegalArgumentException("invalid boolean/presence byte: " + (b & 0xFF));
        }

        /** Reads a length-prefixed strict UTF-8 string. */
        private String readString() {
            int len = readU32();
            requireAvailable(len);
            byte[] slice = Arrays.copyOfRange(buf, pos, pos + len);
            pos += len;
            return Validation.decodeStrictUtf8(slice, "framed string");
        }

        /** Reads an exact enum constant name. */
        private <E extends Enum<E>> E readEnum(Class<E> type) {
            String name = readString();
            try {
                return Enum.valueOf(type, name);
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException("invalid enum constant for " + type.getSimpleName());
            }
        }

        /** Reads a whole-millisecond UTC instant. */
        private Instant readInstant() {
            return Instant.ofEpochMilli(readI64());
        }

        /** Reads a whole-millisecond duration. */
        private Duration readDuration() {
            return Duration.ofMillis(readI64());
        }

        /** Reads an optional string. */
        private Optional<String> readOptionalString() {
            return readBool() ? Optional.of(readString()) : Optional.empty();
        }

        /** Reads an optional instant. */
        private Optional<Instant> readOptionalInstant() {
            return readBool() ? Optional.of(readInstant()) : Optional.empty();
        }

        /** Reads an optional int stored as signed i64. */
        private OptionalInt readOptionalInt() {
            if (!readBool()) {
                return OptionalInt.empty();
            }
            long raw = readI64();
            if (raw < Integer.MIN_VALUE || raw > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("int field out of range");
            }
            return OptionalInt.of((int) raw);
        }

        /** Reads an optional long. */
        private OptionalLong readOptionalLong() {
            return readBool() ? OptionalLong.of(readI64()) : OptionalLong.empty();
        }

        /** Reads a {@link WorkspaceRef}. */
        private WorkspaceRef readWorkspaceRef() {
            TargetRef target = new TargetRef(readString(), readString(), readString());
            return new WorkspaceRef(target, readString(), readI64());
        }

        /** Reads a {@link FileRef}. */
        private FileRef readFileRef() {
            WorkspaceRef ws = readWorkspaceRef();
            Area area = readEnum(Area.class);
            int segCount = readU32Bounded(0, 64);
            List<String> segs = new ArrayList<>(segCount);
            for (int i = 0; i < segCount; i++) {
                segs.add(readString());
            }
            return new FileRef(ws, area, segs);
        }

        /** Reads a {@link BlobRef}. */
        private BlobRef readBlobRef() {
            return new BlobRef(readString(), readString(), readI64());
        }
    }
}
