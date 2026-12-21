package lab.raw;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * SR-LAB UTF-8 JSON Lines observation record and bijective alias tracker for raw peer and relay runs.
 * Emits the exact contract field set without ever logging tokens, query strings, or raw credentials.
 */
public final class ObservationRecord {
    /** Exact ordered field names required on every SR-LAB JSONL observation record. */
    public static final List<String> FIELD_NAMES = List.of(
        "runId", "attempt", "case", "variant", "source", "step", "processRole", "profile",
        "transport", "encoding", "hubVersion", "direction", "connectionAlias", "invocationAlias",
        "event", "ordinal", "payloadDigest", "frameLength", "splitOffset", "faultPhase",
        "outcome", "errorClass", "dispatchCount", "cancelled", "resourceDelta", "elapsedNanos"
    );

    /** Ordered map of all SR-LAB fields for this observation. */
    private final Map<String, Object> fields;

    /**
     * Constructs an immutable observation record from a validated ordered field map.
     *
     * @param fields ordered map containing every field in {@link #FIELD_NAMES}
     */
    private ObservationRecord(Map<String, Object> fields) {
        this.fields = Collections.unmodifiableMap(fields);
    }

    /**
     * Returns an unmodifiable view of this observation's exact SR-LAB fields.
     *
     * @return field map in canonical SR-LAB order
     */
    public Map<String, Object> fields() {
        return fields;
    }

    /**
     * Serializes this observation into a single compact UTF-8 JSON line without a trailing newline.
     *
     * @return single-line JSON string
     */
    public String toJsonLine() {
        return RawJson.stringify(fields);
    }

    /**
     * Creates a new mutable builder initialized with run-scoped context fields.
     *
     * @param runId run identifier
     * @param attempt attempt identifier
     * @param caseId acceptance case identifier (e.g., {@code SR-P02})
     * @param variant scenario variant label
     * @return fluent builder for constructing an {@link ObservationRecord}
     */
    public static Builder builder(String runId, String attempt, String caseId, String variant) {
        return new Builder(runId, attempt, caseId, variant);
    }

    /** Fluent builder ensuring every SR-LAB observation record emits the exact closed field set. */
    public static final class Builder {
        /** Run identifier. */
        private final String runId;
        /** Attempt identifier. */
        private final String attempt;
        /** Case identifier. */
        private final String caseId;
        /** Variant label. */
        private final String variant;
        /** Source component identifier. */
        private String source = "raw-peer";
        /** Step label within the scenario. */
        private String step = "exec";
        /** Process role label. */
        private String processRole = "raw-peer";
        /** Target host or runtime profile. */
        private String profile = "raw";
        /** Transport label. */
        private String transport;
        /** Encoding label. */
        private String encoding;
        /** Negotiated hub protocol version. */
        private Integer hubVersion;
        /** Direction label. */
        private String direction;
        /** Bijective connection alias. */
        private String connectionAlias;
        /** Bijective invocation alias. */
        private String invocationAlias;
        /** Event name. */
        private String event = "observe";
        /** Ordinal counter. */
        private Long ordinal;
        /** Lowercase SHA-256 payload digest. */
        private String payloadDigest;
        /** Framed byte length. */
        private Integer frameLength;
        /** Split offset for fragmentation tests. */
        private Integer splitOffset;
        /** Fault phase label. */
        private String faultPhase;
        /** Outcome label ({@code pass}, {@code fail}, {@code expected_error}, etc.). */
        private String outcome = "pass";
        /** Public error class or HTTP status category. */
        private String errorClass;
        /** Observed dispatch count. */
        private Integer dispatchCount;
        /** Whether cancellation occurred. */
        private Boolean cancelled;
        /** Net resource delta observed. */
        private Long resourceDelta;
        /** Elapsed monotonic nanoseconds. */
        private long elapsedNanos;

        /**
         * Initializes a builder with mandatory scenario identifiers.
         *
         * @param runId run identifier
         * @param attempt attempt identifier
         * @param caseId case identifier
         * @param variant variant identifier
         */
        private Builder(String runId, String attempt, String caseId, String variant) {
            this.runId = runId;
            this.attempt = attempt;
            this.caseId = caseId;
            this.variant = variant;
        }

        /**
         * Sets the event source name.
         *
         * @param source source identifier
         * @return this builder
         */
        public Builder source(String source) {
            this.source = source;
            return this;
        }

        /**
         * Sets the scenario step label.
         *
         * @param step step name
         * @return this builder
         */
        public Builder step(String step) {
            this.step = step;
            return this;
        }

        /**
         * Sets the process role label.
         *
         * @param processRole process role
         * @return this builder
         */
        public Builder processRole(String processRole) {
            this.processRole = processRole;
            return this;
        }

        /**
         * Sets the target profile label.
         *
         * @param profile target profile
         * @return this builder
         */
        public Builder profile(String profile) {
            this.profile = profile;
            return this;
        }

        /**
         * Sets the transport name ({@code WebSockets}, {@code ServerSentEvents}, {@code LongPolling}, {@code HTTP}, {@code TCP}).
         *
         * @param transport transport label
         * @return this builder
         */
        public Builder transport(String transport) {
            this.transport = transport;
            return this;
        }

        /**
         * Sets the wire encoding name ({@code json} or {@code messagepack}).
         *
         * @param encoding encoding label
         * @return this builder
         */
        public Builder encoding(String encoding) {
            this.encoding = encoding;
            return this;
        }

        /**
         * Sets the negotiated hub protocol version.
         *
         * @param hubVersion hub version (1 or 2, or null when inapplicable)
         * @return this builder
         */
        public Builder hubVersion(Integer hubVersion) {
            this.hubVersion = hubVersion;
            return this;
        }

        /**
         * Sets the direction label ({@code client_to_server}, {@code server_to_client}, {@code local}).
         *
         * @param direction direction name
         * @return this builder
         */
        public Builder direction(String direction) {
            this.direction = direction;
            return this;
        }

        /**
         * Sets the bijective connection alias.
         *
         * @param connectionAlias connection alias (never a raw secret token)
         * @return this builder
         */
        public Builder connectionAlias(String connectionAlias) {
            this.connectionAlias = connectionAlias;
            return this;
        }

        /**
         * Sets the bijective invocation alias.
         *
         * @param invocationAlias invocation alias or null
         * @return this builder
         */
        public Builder invocationAlias(String invocationAlias) {
            this.invocationAlias = invocationAlias;
            return this;
        }

        /**
         * Sets the observed event name.
         *
         * @param event event name
         * @return this builder
         */
        public Builder event(String event) {
            this.event = event;
            return this;
        }

        /**
         * Sets the sequence or item ordinal.
         *
         * @param ordinal ordinal number or null
         * @return this builder
         */
        public Builder ordinal(Long ordinal) {
            this.ordinal = ordinal;
            return this;
        }

        /**
         * Sets the lowercase SHA-256 digest of the observed payload.
         *
         * @param payloadDigest 64-hex SHA-256 digest or null
         * @return this builder
         */
        public Builder payloadDigest(String payloadDigest) {
            this.payloadDigest = payloadDigest;
            return this;
        }

        /**
         * Sets the framed wire length in bytes.
         *
         * @param frameLength byte length or null
         * @return this builder
         */
        public Builder frameLength(Integer frameLength) {
            this.frameLength = frameLength;
            return this;
        }

        /**
         * Sets the fragmentation split offset in bytes.
         *
         * @param splitOffset split offset or null
         * @return this builder
         */
        public Builder splitOffset(Integer splitOffset) {
            this.splitOffset = splitOffset;
            return this;
        }

        /**
         * Sets the fault injection phase label.
         *
         * @param faultPhase fault phase or null
         * @return this builder
         */
        public Builder faultPhase(String faultPhase) {
            this.faultPhase = faultPhase;
            return this;
        }

        /**
         * Sets the observation outcome label.
         *
         * @param outcome outcome string
         * @return this builder
         */
        public Builder outcome(String outcome) {
            this.outcome = outcome;
            return this;
        }

        /**
         * Sets the sanitized error class or status code.
         *
         * @param errorClass sanitized error category or null
         * @return this builder
         */
        public Builder errorClass(String errorClass) {
            this.errorClass = errorClass;
            return this;
        }

        /**
         * Sets the observed handler dispatch count.
         *
         * @param dispatchCount dispatch count or null
         * @return this builder
         */
        public Builder dispatchCount(Integer dispatchCount) {
            this.dispatchCount = dispatchCount;
            return this;
        }

        /**
         * Sets whether cancellation was observed.
         *
         * @param cancelled cancellation state or null
         * @return this builder
         */
        public Builder cancelled(Boolean cancelled) {
            this.cancelled = cancelled;
            return this;
        }

        /**
         * Sets the observed resource delta.
         *
         * @param resourceDelta net retained resource delta or null
         * @return this builder
         */
        public Builder resourceDelta(Long resourceDelta) {
            this.resourceDelta = resourceDelta;
            return this;
        }

        /**
         * Sets the monotonic elapsed nanoseconds since scenario start.
         *
         * @param elapsedNanos elapsed nanoseconds
         * @return this builder
         */
        public Builder elapsedNanos(long elapsedNanos) {
            this.elapsedNanos = elapsedNanos;
            return this;
        }

        /**
         * Materializes an immutable {@link ObservationRecord} containing all SR-LAB fields in order.
         *
         * @return constructed observation record
         */
        public ObservationRecord build() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("runId", runId);
            map.put("attempt", attempt);
            map.put("case", caseId);
            map.put("variant", variant);
            map.put("source", source);
            map.put("step", step);
            map.put("processRole", processRole);
            map.put("profile", profile);
            map.put("transport", transport);
            map.put("encoding", encoding);
            map.put("hubVersion", hubVersion);
            map.put("direction", direction);
            map.put("connectionAlias", connectionAlias);
            map.put("invocationAlias", invocationAlias);
            map.put("event", event);
            map.put("ordinal", ordinal);
            map.put("payloadDigest", payloadDigest);
            map.put("frameLength", frameLength);
            map.put("splitOffset", splitOffset);
            map.put("faultPhase", faultPhase);
            map.put("outcome", outcome);
            map.put("errorClass", errorClass);
            map.put("dispatchCount", dispatchCount);
            map.put("cancelled", cancelled);
            map.put("resourceDelta", resourceDelta);
            map.put("elapsedNanos", elapsedNanos);
            return new ObservationRecord(map);
        }
    }

    /**
     * Thread-safe UTF-8 JSONL sink that maintains bijective connection and invocation aliases
     * per direction and computes a running SHA-256 digest of the emitted observation stream.
     */
    public static final class Sink {
        /** Optional output file path for UTF-8 JSONL records. */
        private final Path outputPath;
        /** In-memory copy of all emitted observations for local assertions and digests. */
        private final List<ObservationRecord> records = new ArrayList<>();
        /** Running SHA-256 digest over every emitted JSONL line including LF. */
        private final MessageDigest streamDigest;
        /** Bijective alias map for connection identifiers. */
        private final Map<String, String> connectionAliases = new LinkedHashMap<>();
        /** Bijective alias map for invocation identifiers scoped by direction. */
        private final Map<String, String> invocationAliases = new LinkedHashMap<>();
        /** Monotonic clock origin in nanoseconds. */
        private final long startNanos = System.nanoTime();

        /**
         * Creates an observation sink optionally writing UTF-8 JSONL lines to a file.
         *
         * @param outputPath target JSONL file path, or null for in-memory capture only
         * @throws IOException if creating parent directories or truncating the output file fails
         */
        public Sink(Path outputPath) throws IOException {
            this.outputPath = outputPath;
            try {
                this.streamDigest = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException ex) {
                throw new IllegalStateException("SHA-256 unavailable", ex);
            }
            if (outputPath != null) {
                Path parent = outputPath.toAbsolutePath().getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                Files.writeString(outputPath, "", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            }
        }

        /**
         * Assigns or retrieves a bijective connection alias ({@code conn-1}, {@code conn-2}, ...) for a raw ID.
         *
         * @param rawConnectionId raw connection identifier (never written to output)
         * @return deterministic bijective alias or null if input is null
         */
        public synchronized String aliasConnection(String rawConnectionId) {
            if (rawConnectionId == null) {
                return null;
            }
            return connectionAliases.computeIfAbsent(rawConnectionId,
                ignored -> "conn-" + (connectionAliases.size() + 1));
        }

        /**
         * Assigns or retrieves a bijective invocation alias scoped by direction ({@code c2s-inv-1}, {@code s2c-inv-1}).
         *
         * @param direction direction label
         * @param rawInvocationId raw invocation identifier
         * @return deterministic bijective alias or null if input is null
         */
        public synchronized String aliasInvocation(String direction, String rawInvocationId) {
            if (rawInvocationId == null) {
                return null;
            }
            String prefix = "server_to_client".equals(direction) ? "s2c-inv-" : "c2s-inv-";
            String key = direction + "|" + rawInvocationId;
            return invocationAliases.computeIfAbsent(key,
                ignored -> prefix + (invocationAliases.size() + 1));
        }

        /**
         * Returns elapsed monotonic nanoseconds since this sink was constructed.
         *
         * @return elapsed monotonic nanoseconds
         */
        public long elapsedNanos() {
            return System.nanoTime() - startNanos;
        }

        /**
         * Appends one observation record to memory, updates the stream SHA-256, and writes its JSONL line if configured.
         *
         * @param record immutable observation record to emit
         */
        public synchronized void emit(ObservationRecord record) {
            records.add(record);
            String line = record.toJsonLine() + "\n";
            byte[] utf8 = line.getBytes(StandardCharsets.UTF_8);
            streamDigest.update(utf8);
            if (outputPath != null) {
                try {
                    Files.write(outputPath, utf8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                } catch (IOException ex) {
                    throw new IllegalStateException("Failed writing observation JSONL line", ex);
                }
            }
        }

        /**
         * Returns an immutable snapshot of all emitted observation records.
         *
         * @return list of observation records
         */
        public synchronized List<ObservationRecord> records() {
            return List.copyOf(records);
        }

        /**
         * Computes the lowercase hexadecimal SHA-256 digest of the complete JSONL stream emitted so far.
         *
         * @return 64-character lowercase SHA-256 digest
         */
        public synchronized String streamSha256Hex() {
            try {
                MessageDigest clone = (MessageDigest) streamDigest.clone();
                return HexFormat.of().formatHex(clone.digest());
            } catch (CloneNotSupportedException ex) {
                throw new IllegalStateException("MessageDigest clone failed", ex);
            }
        }
    }
}
