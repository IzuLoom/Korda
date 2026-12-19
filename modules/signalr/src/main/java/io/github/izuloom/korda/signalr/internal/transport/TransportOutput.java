package io.github.izuloom.korda.signalr.internal.transport;

import io.github.izuloom.korda.signalr.internal.wire.frame.FramedPayload;
import io.github.izuloom.korda.signalr.spi.Format;
import java.util.concurrent.CompletionStage;

/**
 * Ordered outbound transport sink owned by one logical connection epoch for sending complete framed payloads.
 */
public interface TransportOutput {

    /**
     * Enqueues one complete framed payload for ordered outbound delivery in the specified wire format.
     *
     * @param format wire transfer format for this frame
     * @param payload immutable framed payload bytes
     * @return observation-only completion stage settling when the transport accepts or finishes writing the payload
     */
    CompletionStage<Void> send(Format format, FramedPayload payload);

    /**
     * Returns the current number of outbound bytes charged to this transport writer, including in-flight data.
     *
     * @return currently buffered and in-flight outbound byte count
     */
    int bufferedBytes();

    /**
     * Returns whether outbound backpressure is currently active (above the pause watermark until below the resume mark).
     *
     * @return {@code true} while outbound writes are paused for backpressure
     */
    boolean isPaused();

    /**
     * Registers a listener invoked when outbound backpressure transitions from paused to writable, or immediately if
     * already writable.
     *
     * @param listener non-null writability callback invoked outside transport locks
     */
    void onWritable(Runnable listener);
}
