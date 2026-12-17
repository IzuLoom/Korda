package io.github.izuloom.korda.release;

import java.io.IOException;

/**
 * Concurrency-safe sink receiving sealed {@link Evidence} observations from scenario workers or
 * external adapters.
 *
 * <p>Implementations persist each immutable record before returning, deduplicate identical
 * transport redelivery, and reject conflicting duplicates with {@link IOException}. Credentials
 * and raw fixtures must never be transmitted to the sink.
 */
@FunctionalInterface
public interface EvidenceSink {

    /**
     * Durably accepts one immutable {@link Evidence} observation.
     *
     * @param item sealed evidence record to persist
     * @throws IOException if persistence fails or a conflicting duplicate observation is detected
     */
    void accept(Evidence item) throws IOException;
}
