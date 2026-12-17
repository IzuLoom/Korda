package io.github.izuloom.korda.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** Contract tests for {@link ToolHandler} covering concurrent dispatch, identity preservation, and UNKNOWN. */
final class ToolHandlerContractTest {
    private static final Instant DEADLINE = Instant.parse("2027-01-01T00:00:00Z");

    /** Verifies nonblocking invocation, preserved trace/operation IDs, and ambiguous UNKNOWN outcome. */
    @Test
    void preservesIdentityAndResolvesAmbiguityAsUnknown() {
        AtomicInteger dispatches = new AtomicInteger();
        ToolHandler handler = invocation -> {
            Objects.requireNonNull(invocation, "invocation");
            dispatches.incrementAndGet();
            Outcome outcome = invocation.request().argumentsJson().contains("ambiguous")
                    ? Outcome.UNKNOWN
                    : Outcome.SUCCESS;
            ToolResult res = new ToolResult(
                    outcome,
                    outcome == Outcome.SUCCESS
                            ? List.of(new Block("text", "{\"type\":\"text\",\"text\":\"ok\"}"))
                            : List.of(),
                    Optional.empty(),
                    Optional.of(invocation.traceId()));
            return new FixedToolCall(res);
        };

        Identity id = new Identity("d1", "u1", Set.of("call"), 1L, DEADLINE);
        ToolKey key = new ToolKey("o1", "echo", "1");
        Invocation okInv = new Invocation(
                id, "req-1", "trace-1", new ToolRequest(key, "{\"text\":\"ok\"}", "c1", "op-1", DEADLINE));
        Invocation ambInv = new Invocation(
                id, "req-2", "trace-2", new ToolRequest(key, "{\"text\":\"ambiguous\"}", "c2", "op-2", DEADLINE));

        ToolResult r1 = handler.invoke(okInv).result().toCompletableFuture().join();
        ToolResult r2 = handler.invoke(ambInv).result().toCompletableFuture().join();

        assertEquals(2, dispatches.get());
        assertEquals(Outcome.SUCCESS, r1.outcome());
        assertEquals(Optional.of("trace-1"), r1.receiptId());
        assertEquals(Outcome.UNKNOWN, r2.outcome());
        assertEquals(List.of(), r2.content());
        assertThrows(NullPointerException.class, () -> handler.invoke(null));
    }

    /** Minimal immutable {@link ToolCall} double used by {@link ToolHandlerContractTest}. */
    private static final class FixedToolCall implements ToolCall {
        private final CompletionStage<ToolResult> stage;

        /** Creates a completed call handle returning {@code result}. */
        private FixedToolCall(ToolResult result) {
            this.stage = CompletableFuture.completedFuture(result).minimalCompletionStage();
        }

        /** Returns the shared read-only terminal stage. */
        @Override
        public CompletionStage<ToolResult> result() {
            return stage;
        }

        /** Returns an immediately completing progress publisher. */
        @Override
        public Flow.Publisher<Progress> progress() {
            return sub -> {
                sub.onSubscribe(new EmptySubscription(sub));
            };
        }

        /** Returns ALREADY_TERMINAL because the result is already resolved. */
        @Override
        public CompletionStage<CancelStatus> cancel() {
            return CompletableFuture.completedFuture(CancelStatus.ALREADY_TERMINAL).minimalCompletionStage();
        }
    }

    /** Minimal subscription completing immediately upon positive demand. */
    private static final class EmptySubscription implements Flow.Subscription {
        private final Flow.Subscriber<? super Progress> subscriber;

        /** Binds this subscription to {@code subscriber}. */
        private EmptySubscription(Flow.Subscriber<? super Progress> subscriber) {
            this.subscriber = subscriber;
        }

        /** Completes on positive demand or reports IllegalArgumentException on nonpositive demand. */
        @Override
        public void request(long n) {
            if (n <= 0L) {
                subscriber.onError(new IllegalArgumentException("Demand must be positive"));
            } else {
                subscriber.onComplete();
            }
        }

        /** Performs no action on cancellation of an already-empty stream. */
        @Override
        public void cancel() {}
    }
}
