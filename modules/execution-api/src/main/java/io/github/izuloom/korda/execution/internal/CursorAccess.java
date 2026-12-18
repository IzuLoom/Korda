package io.github.izuloom.korda.execution.internal;

import io.github.izuloom.korda.execution.AdmissionPolicy;
import io.github.izuloom.korda.execution.CallContext;
import io.github.izuloom.korda.execution.Cursor;
import io.github.izuloom.korda.execution.EventPage;
import io.github.izuloom.korda.execution.ExecutionId;
import io.github.izuloom.korda.execution.ExecutionJournal;
import java.time.Instant;
import java.util.Objects;

/**
 * Authorized cursor validation, minting, and consistent {@link EventPage} access enforcing
 * lower-bound attach floors and per-page reauthorization.
 */
public final class CursorAccess {
    /** Empty cursor referring to position 0 when origin history is still retained. */
    public static final Cursor ORIGIN = new Cursor("");

    /** Prevents instantiation of this stateless cursor access helper. */
    private CursorAccess() {}

    /**
     * Authorizes event observation for {@code ctx} and reads up to {@code limit} (1..256)
     * contiguous events strictly after the resolved maximum of {@code floor} and {@code after}.
     *
     * @param journal durable execution journal
     * @param policy host admission policy
     * @param id target execution identifier
     * @param floor immutable lower-bound replay floor cursor
     * @param after caller-requested starting cursor
     * @param limit maximum events to read ({@code 1..256})
     * @param ctx trusted caller context
     * @param now current UTC instant
     * @return consistent authorized {@link EventPage}
     */
    public static EventPage readEvents(
            ExecutionJournal journal,
            AdmissionPolicy policy,
            ExecutionId id,
            Cursor floor,
            Cursor after,
            int limit,
            CallContext ctx,
            Instant now) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(floor, "floor");
        Objects.requireNonNull(after, "after");
        Validation.requirePageLimit(limit, "limit");
        Objects.requireNonNull(ctx, "ctx");
        ApprovalChecks.require(policy, id, "events", ctx, now);
        EventPage page = Objects.requireNonNull(
                journal.events(id, floor, after, limit, ctx), "journal.events returned null");
        if (page.events().size() > limit) {
            throw Errors.of("INTEGRITY_FAILURE", ctx.traceId());
        }
        return page;
    }

    /**
     * Mints an authorized recipient-scoped {@link Cursor} for retained sequence {@code seq}.
     *
     * @param journal durable execution journal
     * @param id target execution identifier
     * @param seq retained nonnegative sequence number
     * @param ctx trusted caller context
     * @return minted opaque {@link Cursor}
     */
    public static Cursor mint(ExecutionJournal journal, ExecutionId id, long seq, CallContext ctx) {
        Objects.requireNonNull(id, "id");
        if (seq < 0L) {
            throw new IllegalArgumentException("seq must be nonnegative");
        }
        Objects.requireNonNull(ctx, "ctx");
        return Objects.requireNonNull(journal.cursor(id, seq, ctx), "journal.cursor returned null");
    }
}
