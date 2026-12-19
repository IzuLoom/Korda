package io.github.izuloom.korda.signalr.internal.runtime.session;

/**
 * Point-in-time test-observable resource snapshot for a single {@link HubSession}, reporting live slot,
 * byte, timer, and replay balances without disclosing any identities, headers, or payloads.
 *
 * @param state current logical lifecycle state
 * @param activeOrdinaryCalls active ordinary invocations holding an execution permit
 * @param queuedOrdinaryCalls ordinary invocations waiting in the start-order FIFO queue
 * @param parkedOrdinaryCalls ordinary invocations parked awaiting reverse client results
 * @param activeStreamingCalls active streaming or upload-bearing calls
 * @param activeUploadStreams active client-to-server upload stream bindings
 * @param pendingReverseCalls pending server-to-client reverse requests including decodes in progress
 * @param queuedOutboundFrames queued, in-flight, and stream-reserved outbound ordinary frame slots
 * @param queuedOutboundBytes queued, in-flight, and stream-reserved outbound ordinary bytes
 * @param retainedInboundBytes inbound framed bytes retained for waiting calls and buffered upload items
 * @param activeTimers currently registered protocol and operation timers
 * @param replayActive whether stateful reconnect replay is enabled on this session
 * @param replayPendingEntries number of unacknowledged replay ledger entries
 * @param replayBufferedBytes total unacknowledged framed bytes retained in the replay ledger
 */
public record SessionSnapshot(
        SessionLifecycleState state,
        int activeOrdinaryCalls,
        int queuedOrdinaryCalls,
        int parkedOrdinaryCalls,
        int activeStreamingCalls,
        int activeUploadStreams,
        int pendingReverseCalls,
        int queuedOutboundFrames,
        int queuedOutboundBytes,
        int retainedInboundBytes,
        int activeTimers,
        boolean replayActive,
        int replayPendingEntries,
        long replayBufferedBytes) {}
