package io.github.izuloom.korda.execution;

import java.util.concurrent.CompletionStage;

/**
 * Authorized raw output reader port returning bounded byte slices from retained channel spools.
 */
public interface OutputReader {
    /**
     * Reads up to {@code maxBytes} (1 to 65,536) from {@code channel} starting at nonnegative
     * {@code offset} under raw-read authority in {@code ctx}.
     *
     * <p>Returns an empty non-EOF chunk at a live tail, an empty EOF chunk at natural stream end,
     * and fails with {@code OUTPUT_GAP} when reading at or past a truncated prefix boundary.
     *
     * @param id target execution identifier
     * @param channel output channel to read
     * @param offset nonnegative raw byte offset
     * @param maxBytes maximum bytes to read ({@code 1..65536})
     * @param ctx trusted caller context with raw-read authority
     * @return stage completing with the {@link OutputChunk}
     */
    CompletionStage<OutputChunk> read(
            ExecutionId id, Channel channel, long offset, int maxBytes, CallContext ctx);
}
