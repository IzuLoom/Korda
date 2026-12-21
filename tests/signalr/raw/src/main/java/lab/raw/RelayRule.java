package lab.raw;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Programmable fault-injection and barrier rule for {@link LoopbackRelay} with strict hit accounting.
 * Tracks every match, hit, and barrier state so missed triggers fail closed during verification.
 */
public final class RelayRule {
    /** Unique rule identifier. */
    private final String id;
    /** Action name (e.g., {@code reject_ws_upgrade}, {@code hold_frame}, {@code cut_before_frame}). */
    private final String action;
    /** Whether {@link LoopbackRelay#verifyAllRulesHit()} requires this rule to reach {@link #expectedHits}. */
    private final boolean required;
    /** Minimum number of times this rule must fire to be considered satisfied. */
    private final int expectedHits;
    /** Maximum times this rule may fire ({@code -1} means unlimited). */
    private final int maxHits;
    /** Number of initial matching events to skip before firing. */
    private final int afterMatches;
    /** Optional direction filter ({@code client_to_server}, {@code server_to_client}, or {@code any}). */
    private final String direction;
    /** Optional TCP connection epoch filter. */
    private final Integer epoch;
    /** Optional WebSocket connection epoch filter. */
    private final Integer wsEpoch;
    /** Optional HTTP method filter (case-insensitive). */
    private final String httpMethod;
    /** Optional HTTP path substring filter (matched against path without query string). */
    private final String pathContains;
    /** Optional WebSocket upgrade request filter. */
    private final Boolean webSocketUpgrade;
    /** Optional SignalR message type filter (0=Handshake, 1..9). */
    private final Integer messageType;
    /** Optional SignalR target method filter (case-insensitive). */
    private final String target;
    /** Optional SignalR invocation identifier filter (exact). */
    private final String invocationId;
    /** Optional SignalR Ack/Sequence sequenceId filter. */
    private final Long sequenceId;
    /** HTTP status code emitted for {@code reject_ws_upgrade} or {@code fail_http}. */
    private final int httpStatus;
    /** Optional barrier name for hold rules. */
    private final String barrierName;
    /** Corruption mode for {@code corrupt_frame}. */
    private final String corruptMode;
    /** Optional custom hex bytes for {@code corrupt_frame} with {@code custom_hex}. */
    private final String corruptHex;
    /** Optional explicit chunk sizes for {@code fragment_bytes}. */
    private final List<Integer> chunkSizes;
    /** Optional uniform slice size for {@code fragment_bytes}. */
    private final int sliceSize;
    /** Number of frames to combine for {@code coalesce_frames}. */
    private final int coalesceCount;

    /** Total number of candidates matching filters (including skipped {@link #afterMatches}). */
    private final AtomicInteger matchCount = new AtomicInteger();
    /** Firing budget reserved by the pumps, including incomplete actions that cannot count as hits. */
    private final AtomicInteger claimedCount = new AtomicInteger();
    /** Total number of times this rule actually fired. */
    private final AtomicInteger hitCount = new AtomicInteger();
    /** Whether a barrier associated with this rule has been reached. */
    private final AtomicBoolean barrierReached = new AtomicBoolean();
    /** Whether a barrier associated with this rule has been released. */
    private final AtomicBoolean barrierReleased = new AtomicBoolean();

    /**
     * Constructs an immutable rule definition with mutable atomic hit accounting counters.
     *
     * @param builder configured rule builder
     */
    private RelayRule(Builder builder) {
        this.id = builder.id;
        this.action = normalizeAction(builder.action);
        this.required = builder.required;
        this.expectedHits = builder.expectedHits;
        this.maxHits = builder.maxHits;
        this.afterMatches = builder.afterMatches;
        this.direction = builder.direction == null ? "any" : builder.direction.toLowerCase(Locale.ROOT);
        this.epoch = builder.epoch;
        this.wsEpoch = builder.wsEpoch;
        this.httpMethod = builder.httpMethod == null ? null : builder.httpMethod.toUpperCase(Locale.ROOT);
        this.pathContains = builder.pathContains;
        this.webSocketUpgrade = builder.webSocketUpgrade != null
            ? builder.webSocketUpgrade
            : ("reject_ws_upgrade".equals(this.action) ? Boolean.TRUE : null);
        this.messageType = resolveDefaultMessageType(this.action, builder.messageType);
        this.target = builder.target;
        this.invocationId = builder.invocationId;
        this.sequenceId = builder.sequenceId;
        this.httpStatus = builder.httpStatus > 0 ? builder.httpStatus
            : ("reject_ws_upgrade".equals(this.action) ? 502 : 503);
        this.barrierName = builder.barrierName != null && !builder.barrierName.isBlank()
            ? builder.barrierName
            : (isHoldAction(this.action) ? this.id : null);
        this.corruptMode = builder.corruptMode == null ? "flip_byte" : builder.corruptMode.toLowerCase(Locale.ROOT);
        this.corruptHex = builder.corruptHex;
        this.chunkSizes = builder.chunkSizes == null ? List.of() : List.copyOf(builder.chunkSizes);
        this.sliceSize = builder.sliceSize > 0 ? builder.sliceSize : 1;
        this.coalesceCount = builder.coalesceCount > 1 ? builder.coalesceCount : 2;
    }

    /**
     * Validates and canonicalizes a rule action string.
     *
     * @param rawAction raw action string
     * @return canonical lowercase action name
     */
    private static String normalizeAction(String rawAction) {
        if (rawAction == null || rawAction.isBlank()) {
            throw new IllegalArgumentException("Relay rule action must not be blank");
        }
        String norm = rawAction.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        return switch (norm) {
            case "reject_ws_upgrade", "fail_http", "cut_http", "hold_http",
                 "hold_frame", "hold_ack", "hold_completion",
                 "drop_frame", "duplicate_frame", "corrupt_frame",
                 "fragment_bytes", "coalesce_frames", "half_close",
                 "cut_before_frame", "cut_after_frame" -> norm;
            default -> throw new IllegalArgumentException("Unknown relay rule action: " + rawAction);
        };
    }

    /**
     * Applies implicit messageType defaults for specialized hold actions ({@code hold_ack}, {@code hold_completion}).
     *
     * @param action canonical rule action
     * @param explicit explicit messageType or null
     * @return resolved messageType filter or null
     */
    private static Integer resolveDefaultMessageType(String action, Integer explicit) {
        if (explicit != null) {
            return explicit;
        }
        if ("hold_ack".equals(action)) {
            return SignalRFrame.TYPE_ACK;
        }
        if ("hold_completion".equals(action)) {
            return SignalRFrame.TYPE_COMPLETION;
        }
        return null;
    }

    /**
     * Reports whether an action holds traffic on a named barrier.
     *
     * @param action canonical action name
     * @return true for hold actions
     */
    public static boolean isHoldAction(String action) {
        return "hold_http".equals(action) || "hold_frame".equals(action)
            || "hold_ack".equals(action) || "hold_completion".equals(action);
    }

    /**
     * Reports whether this rule applies at the HTTP request stage before WebSocket upgrade.
     *
     * @return true if this rule is an HTTP-level rule
     */
    public boolean isHttpAction() {
        return "reject_ws_upgrade".equals(action) || "fail_http".equals(action)
            || "cut_http".equals(action) || "hold_http".equals(action);
    }

    /**
     * Reports whether this rule applies at the SignalR frame layer over WebSocket.
     *
     * @return true if this rule operates on SignalR frames
     */
    public boolean isFrameAction() {
        return !isHttpAction();
    }

    /**
     * Checks whether this rule matches an incoming HTTP request and attempts to claim one hit budget.
     *
     * @param currentEpoch physical TCP connection epoch
     * @param method HTTP method
     * @param path request path without query string
     * @param isWsUpgrade whether the request requests a WebSocket upgrade
     * @return true if the caller claimed this request and must record application via {@link #markApplied()}
     */
    public boolean tryMatchHttp(int currentEpoch, String method, String path, boolean isWsUpgrade) {
        if (!isHttpAction() || !hasRemainingHits()) {
            return false;
        }
        if (epoch != null && epoch != currentEpoch) {
            return false;
        }
        if (httpMethod != null && !httpMethod.equalsIgnoreCase(method)) {
            return false;
        }
        if (pathContains != null && (path == null || !path.contains(pathContains))) {
            return false;
        }
        if (webSocketUpgrade != null && webSocketUpgrade != isWsUpgrade) {
            return false;
        }
        return claimHit();
    }

    /**
     * Checks whether this rule matches a reassembled SignalR frame and attempts to claim one hit budget.
     *
     * @param currentEpoch physical TCP connection epoch
     * @param currentWsEpoch WebSocket connection epoch
     * @param currentDirection direction ({@code client_to_server} or {@code server_to_client})
     * @param frame decoded SignalR frame
     * @return true if the caller claimed this frame and must record application via {@link #markApplied()}
     */
    public boolean tryMatchFrame(int currentEpoch, int currentWsEpoch, String currentDirection, SignalRFrame frame) {
        if (!acceptsDirection(currentEpoch, currentWsEpoch, currentDirection)) {
            return false;
        }
        if (messageType != null && messageType != frame.messageType()) {
            return false;
        }
        if (target != null && (frame.target() == null || !target.equalsIgnoreCase(frame.target()))) {
            return false;
        }
        if (invocationId != null && !invocationId.equals(frame.invocationId())) {
            return false;
        }
        if (sequenceId != null && !sequenceId.equals(frame.sequenceId())) {
            return false;
        }
        return claimHit();
    }

    /**
     * Checks whether the pump must retain partial records for this rule without consuming its budget.
     *
     * @param currentEpoch physical TCP epoch
     * @param currentWsEpoch WebSocket epoch
     * @param currentDirection traffic direction
     * @return true when the rule could select a record on this pump
     */
    boolean acceptsDirection(int currentEpoch, int currentWsEpoch, String currentDirection) {
        return isFrameAction() && hasRemainingHits()
            && ("any".equals(direction) || direction.equalsIgnoreCase(currentDirection))
            && (epoch == null || epoch == currentEpoch)
            && (wsEpoch == null || wsEpoch == currentWsEpoch);
    }

    /**
     * Checks whether this rule still has remaining firing budget.
     *
     * @return true if the limit is unbounded or another action can be claimed
     */
    public boolean hasRemainingHits() {
        return maxHits < 0 || claimedCount.get() < maxHits;
    }

    /**
     * Atomically advances match count, skips {@link #afterMatches}, and claims one hit within {@link #maxHits}.
     *
     * @return true if a hit was claimed
     */
    private synchronized boolean claimHit() {
        int m = matchCount.incrementAndGet();
        if (m <= afterMatches) {
            return false;
        }
        if (!hasRemainingHits()) {
            return false;
        }
        claimedCount.incrementAndGet();
        return true;
    }

    /** Credits one reserved action once the owning pump applies it, never while a batch is incomplete. */
    void markApplied() {
        hitCount.incrementAndGet();
    }

    /** Marks this rule's barrier as reached. */
    public void markBarrierReached() {
        barrierReached.set(true);
    }

    /** Marks this rule's barrier as released. */
    public void markBarrierReleased() {
        barrierReleased.set(true);
    }

    /**
     * Returns this rule's unique identifier.
     *
     * @return rule identifier
     */
    public String id() {
        return id;
    }

    /**
     * Returns the canonical action name for this rule.
     *
     * @return action name
     */
    public String action() {
        return action;
    }

    /**
     * Reports whether this rule must fire to pass fail-closed verification.
     *
     * @return true when required
     */
    public boolean required() {
        return required;
    }

    /**
     * Returns the minimum required number of hits.
     *
     * @return expected hit count
     */
    public int expectedHits() {
        return expectedHits;
    }

    /**
     * Returns the observed number of times this rule has fired.
     *
     * @return actual hit count
     */
    public int hitCount() {
        return hitCount.get();
    }

    /**
     * Reports whether this rule has met its expected hit count.
     *
     * @return true when {@code hitCount() >= expectedHits()}
     */
    public boolean isSatisfied() {
        return hitCount.get() >= expectedHits;
    }

    /**
     * Returns the configured HTTP status for HTTP rejection actions.
     *
     * @return HTTP status code
     */
    public int httpStatus() {
        return httpStatus;
    }

    /**
     * Returns the barrier name associated with this rule, or null.
     *
     * @return barrier name or null
     */
    public String barrierName() {
        return barrierName;
    }

    /**
     * Returns the corruption mode for {@code corrupt_frame}.
     *
     * @return corruption mode string
     */
    public String corruptMode() {
        return corruptMode;
    }

    /**
     * Returns the custom hex string for {@code corrupt_frame} when configured.
     *
     * @return custom hex string or null
     */
    public String corruptHex() {
        return corruptHex;
    }

    /**
     * Returns explicit byte-slice chunk sizes for {@code fragment_bytes}.
     *
     * @return unmodifiable list of chunk sizes
     */
    public List<Integer> chunkSizes() {
        return chunkSizes;
    }

    /**
     * Returns uniform byte slice size for {@code fragment_bytes} when {@link #chunkSizes()} is empty.
     *
     * @return positive slice size in bytes
     */
    public int sliceSize() {
        return sliceSize;
    }

    /**
     * Returns the number of consecutive frames buffered by {@code coalesce_frames}.
     *
     * @return frame coalesce count
     */
    public int coalesceCount() {
        return coalesceCount;
    }

    /**
     * Serializes this rule's configuration and live hit accounting state into a JSON-ready map.
     *
     * @return insertion-ordered status map
     */
    public Map<String, Object> toStatusMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", id);
        map.put("action", action);
        map.put("required", required);
        map.put("expectedHits", expectedHits);
        map.put("hitCount", hitCount.get());
        map.put("satisfied", isSatisfied());
        map.put("barrierName", barrierName);
        map.put("barrierReached", barrierReached.get());
        map.put("barrierReleased", barrierReleased.get());
        return Collections.unmodifiableMap(map);
    }

    /**
     * Parses a {@link RelayRule} from a JSON object received on the control HTTP API.
     *
     * @param obj parsed JSON object
     * @param fallbackId generated rule identifier used when {@code id} is omitted
     * @return constructed {@link RelayRule}
     */
    public static RelayRule fromJson(Map<String, Object> obj, String fallbackId) {
        String id = RawJson.optionalString(obj, "id");
        if (id == null || id.isBlank()) {
            id = fallbackId;
        }
        String action = RawJson.optionalString(obj, "action");
        Builder b = builder(id, action);
        Boolean req = RawJson.optionalBoolean(obj, "required");
        if (req != null) {
            b.required(req);
        }
        Integer expHits = RawJson.optionalInt(obj, "expectedHits");
        if (expHits != null) {
            b.expectedHits(expHits);
        }
        Integer maxH = RawJson.optionalInt(obj, "maxHits");
        if (maxH != null) {
            b.maxHits(maxH);
        }
        Integer after = RawJson.optionalInt(obj, "afterMatches");
        if (after != null) {
            b.afterMatches(after);
        }
        b.direction(RawJson.optionalString(obj, "direction"));
        b.epoch(RawJson.optionalInt(obj, "epoch"));
        b.wsEpoch(RawJson.optionalInt(obj, "wsEpoch"));
        b.httpMethod(RawJson.optionalString(obj, "httpMethod"));
        b.pathContains(RawJson.optionalString(obj, "pathContains"));
        b.webSocketUpgrade(RawJson.optionalBoolean(obj, "isWebSocketUpgrade"));
        b.messageType(RawJson.optionalInt(obj, "messageType"));
        b.target(RawJson.optionalString(obj, "target"));
        b.invocationId(RawJson.optionalString(obj, "invocationId"));
        b.sequenceId(RawJson.optionalLong(obj, "sequenceId"));
        Integer status = RawJson.optionalInt(obj, "httpStatus");
        if (status != null) {
            b.httpStatus(status);
        }
        b.barrierName(RawJson.optionalString(obj, "barrierName"));
        b.corruptMode(RawJson.optionalString(obj, "corruptMode"));
        b.corruptHex(RawJson.optionalString(obj, "corruptHex"));
        Integer slice = RawJson.optionalInt(obj, "sliceSize");
        if (slice != null) {
            b.sliceSize(slice);
        }
        Integer coalesce = RawJson.optionalInt(obj, "coalesceCount");
        if (coalesce != null) {
            b.coalesceCount(coalesce);
        }
        Object rawChunks = obj.get("chunkSizes");
        if (rawChunks instanceof List<?> list) {
            List<Integer> sizes = new ArrayList<>(list.size());
            for (Object item : list) {
                if (item instanceof Number n && n.intValue() > 0) {
                    sizes.add(n.intValue());
                } else {
                    throw new IllegalArgumentException("chunkSizes must contain positive integers");
                }
            }
            b.chunkSizes(sizes);
        }
        return b.build();
    }

    /**
     * Starts a fluent builder for constructing a {@link RelayRule} programmatically from Java.
     *
     * @param id unique rule identifier
     * @param action action name
     * @return fluent rule builder
     */
    public static Builder builder(String id, String action) {
        return new Builder(id, action);
    }

    /** Fluent builder for {@link RelayRule}. */
    public static final class Builder {
        /** Rule identifier. */
        private final String id;
        /** Action name. */
        private final String action;
        /** Required hit flag. */
        private boolean required = true;
        /** Minimum expected hits. */
        private int expectedHits = 1;
        /** Maximum allowed hits. */
        private int maxHits = 1;
        /** Initial matches to skip. */
        private int afterMatches;
        /** Direction filter. */
        private String direction;
        /** TCP epoch filter. */
        private Integer epoch;
        /** WebSocket epoch filter. */
        private Integer wsEpoch;
        /** HTTP method filter. */
        private String httpMethod;
        /** HTTP path filter. */
        private String pathContains;
        /** WebSocket upgrade filter. */
        private Boolean webSocketUpgrade;
        /** SignalR messageType filter. */
        private Integer messageType;
        /** SignalR target filter. */
        private String target;
        /** SignalR invocationId filter. */
        private String invocationId;
        /** SignalR sequenceId filter. */
        private Long sequenceId;
        /** HTTP status override. */
        private int httpStatus;
        /** Barrier name. */
        private String barrierName;
        /** Frame corruption mode. */
        private String corruptMode;
        /** Custom corruption hex payload. */
        private String corruptHex;
        /** Explicit chunk sizes. */
        private List<Integer> chunkSizes;
        /** Uniform byte slice size. */
        private int sliceSize = 1;
        /** Number of frames to coalesce. */
        private int coalesceCount = 2;

        /**
         * Creates a rule builder with mandatory identifier and action.
         *
         * @param id unique rule identifier
         * @param action action name
         */
        private Builder(String id, String action) {
            if (id == null || id.isBlank()) {
                throw new IllegalArgumentException("Rule id must not be blank");
            }
            this.id = id;
            this.action = action;
        }

        /**
         * Configures whether this rule is required to fire during verification.
         *
         * @param required true to fail closed if missed
         * @return this builder
         */
        public Builder required(boolean required) {
            this.required = required;
            return this;
        }

        /**
         * Sets the minimum number of times this rule must fire.
         *
         * @param expectedHits expected hit count
         * @return this builder
         */
        public Builder expectedHits(int expectedHits) {
            this.expectedHits = expectedHits;
            return this;
        }

        /**
         * Sets the maximum number of times this rule may fire ({@code -1} for unlimited).
         *
         * @param maxHits maximum hits
         * @return this builder
         */
        public Builder maxHits(int maxHits) {
            this.maxHits = maxHits;
            return this;
        }

        /**
         * Sets the number of matching frames or requests to skip before firing.
         *
         * @param afterMatches matches to skip
         * @return this builder
         */
        public Builder afterMatches(int afterMatches) {
            this.afterMatches = afterMatches;
            return this;
        }

        /**
         * Sets the direction filter ({@code client_to_server}, {@code server_to_client}, or {@code any}).
         *
         * @param direction direction filter
         * @return this builder
         */
        public Builder direction(String direction) {
            this.direction = direction;
            return this;
        }

        /**
         * Restricts matching to a specific physical TCP epoch.
         *
         * @param epoch TCP connection epoch
         * @return this builder
         */
        public Builder epoch(Integer epoch) {
            this.epoch = epoch;
            return this;
        }

        /**
         * Restricts matching to a specific WebSocket connection epoch.
         *
         * @param wsEpoch WebSocket connection epoch
         * @return this builder
         */
        public Builder wsEpoch(Integer wsEpoch) {
            this.wsEpoch = wsEpoch;
            return this;
        }

        /**
         * Restricts matching to an HTTP method.
         *
         * @param httpMethod HTTP method name
         * @return this builder
         */
        public Builder httpMethod(String httpMethod) {
            this.httpMethod = httpMethod;
            return this;
        }

        /**
         * Restricts matching to HTTP paths containing this substring.
         *
         * @param pathContains path substring
         * @return this builder
         */
        public Builder pathContains(String pathContains) {
            this.pathContains = pathContains;
            return this;
        }

        /**
         * Restricts matching to WebSocket upgrade requests when true or non-upgrade requests when false.
         *
         * @param webSocketUpgrade WebSocket upgrade flag
         * @return this builder
         */
        public Builder webSocketUpgrade(Boolean webSocketUpgrade) {
            this.webSocketUpgrade = webSocketUpgrade;
            return this;
        }

        /**
         * Restricts matching to a SignalR message type (0=Handshake, 1..9).
         *
         * @param messageType SignalR message type
         * @return this builder
         */
        public Builder messageType(Integer messageType) {
            this.messageType = messageType;
            return this;
        }

        /**
         * Restricts matching to a SignalR target method name (case-insensitive).
         *
         * @param target hub method name
         * @return this builder
         */
        public Builder target(String target) {
            this.target = target;
            return this;
        }

        /**
         * Restricts matching to an exact SignalR invocation identifier.
         *
         * @param invocationId invocation identifier
         * @return this builder
         */
        public Builder invocationId(String invocationId) {
            this.invocationId = invocationId;
            return this;
        }

        /**
         * Restricts matching to an exact Ack/Sequence number.
         *
         * @param sequenceId sequence number
         * @return this builder
         */
        public Builder sequenceId(Long sequenceId) {
            this.sequenceId = sequenceId;
            return this;
        }

        /**
         * Sets the HTTP status code for rejection/failure actions.
         *
         * @param httpStatus HTTP status code
         * @return this builder
         */
        public Builder httpStatus(int httpStatus) {
            this.httpStatus = httpStatus;
            return this;
        }

        /**
         * Sets the named barrier for hold actions.
         *
         * @param barrierName barrier identifier
         * @return this builder
         */
        public Builder barrierName(String barrierName) {
            this.barrierName = barrierName;
            return this;
        }

        /**
         * Sets the frame corruption strategy ({@code flip_byte}, {@code truncate}, {@code bad_json}, {@code bad_varint}, {@code custom_hex}).
         *
         * @param corruptMode corruption mode
         * @return this builder
         */
        public Builder corruptMode(String corruptMode) {
            this.corruptMode = corruptMode;
            return this;
        }

        /**
         * Sets raw replacement bytes as hexadecimal for {@code corrupt_frame} with {@code custom_hex}.
         *
         * @param corruptHex hexadecimal byte string
         * @return this builder
         */
        public Builder corruptHex(String corruptHex) {
            this.corruptHex = corruptHex;
            return this;
        }

        /**
         * Sets explicit byte-slice lengths for {@code fragment_bytes}.
         *
         * @param chunkSizes ordered chunk sizes in bytes
         * @return this builder
         */
        public Builder chunkSizes(List<Integer> chunkSizes) {
            this.chunkSizes = chunkSizes;
            return this;
        }

        /**
         * Sets uniform byte-slice size for {@code fragment_bytes}.
         *
         * @param sliceSize bytes per slice
         * @return this builder
         */
        public Builder sliceSize(int sliceSize) {
            this.sliceSize = sliceSize;
            return this;
        }

        /**
         * Sets how many frames to coalesce together for {@code coalesce_frames}.
         *
         * @param coalesceCount frame count to batch
         * @return this builder
         */
        public Builder coalesceCount(int coalesceCount) {
            this.coalesceCount = coalesceCount;
            return this;
        }

        /**
         * Builds the immutable {@link RelayRule} instance.
         *
         * @return constructed rule
         */
        public RelayRule build() {
            return new RelayRule(this);
        }
    }
}
