package io.github.izuloom.korda.signalr.internal.runtime.session;

import io.github.izuloom.korda.signalr.HubFailure;
import io.github.izuloom.korda.signalr.internal.runtime.replay.ReplayPump;
import io.github.izuloom.korda.signalr.internal.runtime.replay.ReplayWindow;
import io.github.izuloom.korda.signalr.internal.transport.TransportOutput;
import io.github.izuloom.korda.signalr.internal.wire.frame.BodyCodec;
import io.github.izuloom.korda.signalr.internal.wire.frame.FramedPayload;
import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Direct adapter binding a stateful-reconnect-eligible {@link HubSession} to SR-ACK's
 * {@link ReplayWindow} and {@link ReplayPump}.
 */
final class SessionReplayAdapter {

    private final ReplayWindow window;
    private final ReplayPump pump;
    private final Consumer<Runnable> postToSession;

    /**
     * Creates an enabled replay adapter wrapping a fresh {@link ReplayWindow} and {@link ReplayPump}.
     *
     * @param bufferLimitBytes configured {@code statefulReconnectBufferBytes}
     * @param bodyCodec negotiated Hub body codec
     * @param timerScheduler monotonic timer scheduler wired to session timer tracking
     * @param nanoClock monotonic nanosecond clock
     * @param postToSession queues write outcomes in the same order as physical transport events
     * @param onTerminalFailure callback invoked when replay hits a terminal protocol or timeout failure
     */
    SessionReplayAdapter(
            int bufferLimitBytes,
            BodyCodec bodyCodec,
            ReplayPump.TimerScheduler timerScheduler,
            LongSupplier nanoClock,
            Consumer<Runnable> postToSession,
            Consumer<HubFailure.Code> onTerminalFailure) {
        this.postToSession = Objects.requireNonNull(postToSession, "postToSession");
        this.window = ReplayWindow.enabled(bufferLimitBytes, nanoClock);
        this.pump = new ReplayPump(window, bodyCodec, timerScheduler, nanoClock, onTerminalFailure);
    }

    /**
     * Attaches the initial transport epoch after the Hub handshake response has been handed off.
     *
     * @param epoch initial physical epoch
     * @param writer initial transport output writer
     */
    void attachInitial(long epoch, TransportOutput writer) {
        pump.attachInitialFrameWriter(epoch, toFrameWriter(writer));
    }

    /**
     * Returns whether the replay window is awaiting the peer's initial {@code Sequence} frame on a
     * resumed epoch.
     *
     * @return {@code true} while expecting peer Sequence
     */
    boolean isExpectingSequence() {
        return window.isExpectingSequence();
    }

    /**
     * Returns whether an outbound replay pass is currently running.
     *
     * @return {@code true} while outbound replay is active
     */
    boolean isOutboundReplaying() {
        return window.isReplayActive() || pump.pumpSnapshot().replaying();
    }

    /**
     * Classifies a decoded non-Close, non-Sequence, non-Ack inbound frame against the SR-ACK inbound
     * sequence space.
     *
     * @param trackable {@code true} for Hub types 1..5, {@code false} for Ping or Skipped
     * @param canAdmitIngress {@code true} if bounded session ingress can accept the frame now
     * @return SR-ACK inbound decision
     */
    ReplayWindow.InboundDecision classifyInbound(boolean trackable, boolean canAdmitIngress) {
        return window.classifyInbound(trackable, canAdmitIngress);
    }

    /**
     * Delivers a peer {@code Sequence(sequenceId)} control frame on {@code epoch}.
     *
     * @param epoch current physical epoch
     * @param sequenceId peer-reported starting sequence number
     * @return SR-ACK control result
     */
    ReplayWindow.ControlResult onPeerSequence(long epoch, long sequenceId) {
        return pump.onPeerSequence(epoch, sequenceId);
    }

    /**
     * Delivers a peer {@code Ack(ackId)} control frame on {@code epoch}.
     *
     * @param epoch current physical epoch
     * @param ackId peer-reported cumulative acknowledgment number
     * @return SR-ACK acknowledgment result
     */
    ReplayWindow.AckResult onPeerAck(long epoch, long ackId) {
        return pump.onPeerAck(epoch, ackId);
    }

    /**
     * Submits one trackable outbound Hub frame through {@link ReplayPump}'s numbered ledger and writer lane.
     *
     * @param payload immutable framed outbound payload
     * @return outbound submission handle tracking numbering and settlement
     */
    ReplayPump.OutboundSubmission submitOutboundTrackable(FramedPayload payload) {
        return pump.submitOutboundTrackable(payload);
    }

    /**
     * Attempts to send a coalesced Hub {@code Ping} if the current epoch writer is idle and not replaying.
     *
     * @param epoch current physical epoch
     * @param pingPayload immutable framed Ping payload
     * @return {@code true} if the Ping was dispatched
     */
    boolean trySendPing(long epoch, FramedPayload pingPayload) {
        return pump.trySendPing(epoch, pingPayload);
    }

    /**
     * Evaluates the 1-second cumulative Ack schedule and sends a coalesced {@code Ack} if due and writable.
     *
     * @param epoch current physical epoch
     * @return completion stage settling when the due Ack flushes or immediately when none is due
     */
    CompletionStage<Void> sendDueAckIfReady(long epoch) {
        return pump.sendDueAckIfReady(epoch);
    }

    /**
     * Fences {@code epoch} on an eligible unexpected transport detach and discards any held undecided frame.
     *
     * @param epoch detached physical epoch
     */
    void detach(long epoch) {
        window.discardUndecidedOnDetach();
        pump.detach(epoch);
    }

    /**
     * Starts an outbound replay pass on replacement {@code newEpoch} using {@code writer}.
     *
     * @param newEpoch strictly increasing replacement epoch
     * @param writer fresh replacement writer
     * @return stage settling with {@link ReplayPump.ReplayOutcome} or failing terminally
     */
    CompletionStage<ReplayPump.ReplayOutcome> startReplay(long newEpoch, TransportOutput writer) {
        return pump.startReplayWithFrameWriter(newEpoch, toFrameWriter(writer));
    }

    /**
     * Closes the replay pump and window, releasing all entries, leases, timers, and waiters.
     */
    void close() {
        pump.close();
    }

    /**
     * Returns the number of currently retained unacknowledged outbound frames.
     *
     * @return pending replay entry count
     */
    int pendingEntries() {
        return window.snapshot().entryCount();
    }

    /**
     * Returns the exact sum of currently retained unacknowledged outbound framed bytes.
     *
     * @return buffered replay bytes
     */
    long bufferedBytes() {
        return window.snapshot().bytes();
    }

    /**
     * Adapts a {@link TransportOutput} into a {@link ReplayPump.FrameWriter} copying each frame view into
     * an immutable {@link FramedPayload}. Serialize both success and failure on the session queue
     * so a retired writer's completion cannot overtake its detach notification.
     *
     * @param writer target transport output
     * @return adapted frame writer
     */
    private ReplayPump.FrameWriter toFrameWriter(TransportOutput writer) {
        Objects.requireNonNull(writer, "writer");
        return (format, buf) -> {
            ByteBuffer dup = buf.asReadOnlyBuffer();
            byte[] bytes = new byte[dup.remaining()];
            dup.get(bytes);
            CompletableFuture<Void> ordered = new CompletableFuture<>();
            writer.send(format, FramedPayload.copyOf(bytes)).whenComplete((_, failure) ->
                    postToSession.accept(() -> {
                        if (failure == null) {
                            ordered.complete(null);
                        } else {
                            ordered.completeExceptionally(failure);
                        }
                    }));
            return ordered;
        };
    }
}
