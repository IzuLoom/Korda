package io.github.izuloom.korda.signalr;

import java.util.concurrent.CompletionStage;

/**
 * Trusted server capability for managing path-scoped SignalR group memberships.
 */
public interface HubGroups {

    /**
     * Idempotently adds the logical connection identified by {@code connectionId} to {@code group}.
     *
     * @param connectionId non-null, non-empty logical connection identifier
     * @param group non-null group name, 1 to 256 UTF-8 bytes without ISO control characters
     * @return observation-only completion stage completing when the membership update finishes
     * @throws NullPointerException if {@code connectionId} or {@code group} is null
     * @throws IllegalArgumentException if {@code connectionId} or {@code group} is malformed
     */
    CompletionStage<Void> add(String connectionId, String group);

    /**
     * Idempotently removes the logical connection identified by {@code connectionId} from {@code group}.
     *
     * @param connectionId non-null, non-empty logical connection identifier
     * @param group non-null group name, 1 to 256 UTF-8 bytes without ISO control characters
     * @return observation-only completion stage completing when the membership update finishes
     * @throws NullPointerException if {@code connectionId} or {@code group} is null
     * @throws IllegalArgumentException if {@code connectionId} or {@code group} is malformed
     */
    CompletionStage<Void> remove(String connectionId, String group);
}
