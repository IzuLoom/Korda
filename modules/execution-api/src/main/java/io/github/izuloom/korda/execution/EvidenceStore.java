package io.github.izuloom.korda.execution;

/**
 * Synchronous protected bounded output spool port enforcing owner-epoch fencing, contiguous offset
 * appends, independent observed and retained SHA-256 accounting, authorized reads, and idempotent
 * single-seal channel freezing.
 */
public interface EvidenceStore {
    /**
     * Appends {@code bytes} strictly at the next contiguous {@code offset} under live owner fence
     * {@code writerEpoch}, hashing all observed bytes and retaining up to the spec's per-channel
     * cap.
     *
     * @param id owning execution identifier
     * @param writerEpoch live fencing epoch of the active owner
     * @param channel target output channel
     * @param offset exact expected next observed byte offset
     * @param bytes raw bytes read from the process pipe
     */
    void append(ExecutionId id, long writerEpoch, Channel channel, long offset, byte[] bytes);

    /**
     * Reads up to {@code maxBytes} (1..65536) from the retained prefix of {@code channel} starting
     * at nonnegative {@code offset} under raw-read authority in {@code ctx}.
     *
     * @param id target execution identifier
     * @param channel output channel to read
     * @param offset nonnegative raw byte offset
     * @param maxBytes maximum bytes to read ({@code 1..65536})
     * @param ctx trusted caller context with raw-read authority
     * @return retained {@link OutputChunk}
     */
    OutputChunk read(ExecutionId id, Channel channel, long offset, int maxBytes, CallContext ctx);

    /**
     * Seals {@code channel} idempotently under live owner fence {@code writerEpoch}, recording
     * {@code eof} and marking {@code truncated=true} whenever bytes were omitted or {@code eof} is
     * {@code false}. Repeated freezes return the identical stored {@link ChannelEnd}.
     *
     * @param id owning execution identifier
     * @param writerEpoch live fencing epoch of the active owner
     * @param channel channel to seal
     * @param eof {@code true} only for confirmed stream EOF or known never-started execution
     * @return immutable sealed {@link ChannelEnd}
     */
    ChannelEnd freeze(ExecutionId id, long writerEpoch, Channel channel, boolean eof);
}
