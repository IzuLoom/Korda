package io.github.izuloom.korda.harness.adk.internal.recovery;

import io.github.izuloom.korda.harness.Commit;
import io.github.izuloom.korda.harness.EventHeader;
import io.github.izuloom.korda.harness.RunChannel;
import io.github.izuloom.korda.harness.RunEvent;
import io.github.izuloom.korda.harness.adk.JournalEvent;
import io.github.izuloom.korda.harness.adk.JournalKey;
import io.github.izuloom.korda.harness.adk.Projection;
import io.github.izuloom.korda.harness.adk.SessionJournal;
import io.github.izuloom.korda.harness.adk.internal.AdkChecks;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;

/**
 * Serialized per-session outbox projection pump bridging {@link SessionJournal#pending(JournalKey, int)}
 * into {@link RunChannel#project} and contiguous {@link SessionJournal#acknowledge} (AD-3 / AD-J06 / AD-R04).
 *
 * <p>Drains pending projections strictly in ascending sequence order without skipping poison
 * records, emits an empty event batch for internal checkpoints while still recording the source
 * receipt, and acknowledges each projection only after the {@code RunStore} commit succeeds.</p>
 */
public final class ProjectionPump {
    /** Maximum projections fetched per pending batch per ADK-01. */
    public static final int BATCH_LIMIT = 100;

    private final SessionJournal journal;

    /** Constructs a projection pump backed by {@code journal}. */
    public ProjectionPump(SessionJournal journal) {
        this.journal = AdkChecks.requireNonNull(journal, "journal");
    }

    /**
     * Drains all currently pending outbox projections for {@code key} through {@code channel}
     * using {@code eventFactory} to translate each {@link JournalEvent} into zero or more public
     * {@link RunEvent} factories (empty list for internal checkpoints).
     *
     * @param key durable session key
     * @param channel active serialized run channel
     * @param eventFactory pure factory mapping each journal event to public run event factories
     * @return stage completing with the count of projections acknowledged during this drain
     */
    public CompletionStage<Integer> drainPending(
            JournalKey key,
            RunChannel channel,
            Function<JournalEvent, List<Function<EventHeader, RunEvent>>> eventFactory) {
        AdkChecks.requireNonNull(key, "key");
        AdkChecks.requireNonNull(channel, "channel");
        AdkChecks.requireNonNull(eventFactory, "eventFactory");
        return drainPage(key, channel, eventFactory, 0);
    }

    /** Recursively fetches and processes pages of pending projections in strict sequence order. */
    private CompletionStage<Integer> drainPage(
            JournalKey key,
            RunChannel channel,
            Function<JournalEvent, List<Function<EventHeader, RunEvent>>> eventFactory,
            int totalApplied) {
        return journal.pending(key, BATCH_LIMIT).thenCompose(batch -> {
            if (batch.isEmpty()) {
                return CompletableFuture.completedFuture(totalApplied);
            }
            return applySequential(key, channel, eventFactory, batch, 0, totalApplied)
                    .thenCompose(nextTotal -> batch.size() == BATCH_LIMIT
                            ? drainPage(key, channel, eventFactory, nextTotal)
                            : CompletableFuture.completedFuture(nextTotal));
        });
    }

    /** Applies one pending projection batch strictly in sequence order without skipping errors. */
    private CompletionStage<Integer> applySequential(
            JournalKey key,
            RunChannel channel,
            Function<JournalEvent, List<Function<EventHeader, RunEvent>>> eventFactory,
            List<Projection> batch,
            int idx,
            int totalApplied) {
        if (idx >= batch.size()) {
            return CompletableFuture.completedFuture(totalApplied);
        }
        Projection proj = batch.get(idx);
        JournalEvent ev = proj.event();
        List<Function<EventHeader, RunEvent>> factories = eventFactory.apply(ev);
        return channel.project(
                        key.sessionRef(),
                        ev.eventId(),
                        ev.digest(),
                        ev.seq(),
                        factories != null ? factories : List.of())
                .thenCompose((Commit commit) -> journal.acknowledge(
                        key, proj.outboxId(), ev.digest(), commit.watermark()))
                .thenCompose(ignored -> applySequential(
                        key, channel, eventFactory, batch, idx + 1, totalApplied + 1));
    }
}
