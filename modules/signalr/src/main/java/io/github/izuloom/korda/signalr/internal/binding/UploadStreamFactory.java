package io.github.izuloom.korda.signalr.internal.binding;

import io.github.izuloom.korda.signalr.HubCodec;

/**
 * Factory creating bounded provisional upload publishers for client stream identifiers during argument binding.
 */
public interface UploadStreamFactory {

    /**
     * Creates a provisional upload publisher bound to {@code streamId} and decoding items with {@code codec}.
     *
     * @param <T> decoded stream item type
     * @param streamId non-empty client upload stream identifier
     * @param codec non-null stream item codec
     * @return newly created provisional bounded upload publisher
     */
    <T> BoundedUploadPublisher<T> create(String streamId, HubCodec<T> codec);
}
