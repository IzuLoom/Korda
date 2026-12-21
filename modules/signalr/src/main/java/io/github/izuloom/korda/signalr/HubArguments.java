package io.github.izuloom.korda.signalr;

import java.util.concurrent.Flow;

/**
 * Invocation-local single-pass cursor exposing ordered ordinary arguments and client upload streams independently.
 */
public interface HubArguments {

    /**
     * Consumes and decodes the next ordinary positional wire argument using {@code codec}.
     *
     * @param <T> decoded argument type
     * @param codec non-null argument codec
     * @return decoded non-null argument value
     * @throws NullPointerException if {@code codec} is null
     * @throws IllegalStateException outside the active decode callback or on another thread
     * @throws IllegalArgumentException if no ordinary argument remains or decoding fails
     */
    <T> T next(HubCodec<T> codec);

    /**
     * Consumes the next client upload stream identifier and binds it to a single-subscriber typed publisher.
     *
     * @param <T> decoded stream item type
     * @param codec non-null stream item codec
     * @return single-subscriber upload publisher
     * @throws NullPointerException if {@code codec} is null
     * @throws IllegalStateException outside the active decode callback or on another thread
     * @throws IllegalArgumentException if no upload stream identifier remains
     */
    <T> Flow.Publisher<T> upload(HubCodec<T> codec);
}
