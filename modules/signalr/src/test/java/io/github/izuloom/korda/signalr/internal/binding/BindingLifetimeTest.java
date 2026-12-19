package io.github.izuloom.korda.signalr.internal.binding;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.HubCodec;
import io.github.izuloom.korda.signalr.HubCodecs;
import io.github.izuloom.korda.signalr.HubValue;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** Checks the boundary between provisional decoding and publication to an application. */
final class BindingLifetimeTest {

    private static final FailureFactory NO_FAILURE = (code, message) -> {
        throw new AssertionError("Unexpected binding failure " + code);
    };
    private final AtomicInteger releases = new AtomicInteger();
    private final UploadStreamFactory factory = new UploadStreamFactory() {
        /**
         * Charges one disposal callback to the current test for each provisional publisher.
         *
         * @param <T> upload element type
         * @param streamId upload identifier
         * @param codec application item codec
         * @return gated publisher
         */
        @Override
        public <T> BoundedUploadPublisher<T> create(String streamId, HubCodec<T> codec) {
            return new BoundedUploadPublisher<>(streamId, codec, 2, NO_FAILURE, true, releases::incrementAndGet);
        }
    };

    /** A binder cannot convert an invalid argument into a successful call by catching a codec exception. */
    @Test
    void caughtCodecFailureDisposesProvisionalUpload() {
        var cursor = new ArgumentCursor(List.of(new HubValue.Text("bad")), List.of("a"), factory);
        assertThrows(IllegalArgumentException.class, () -> cursor.bind(args -> {
            var provisional = args.upload(HubCodecs.text());
            assertThrows(IllegalArgumentException.class, () -> args.next(HubCodecs.int32()));
            return provisional;
        }));
        assertEquals(1, releases.get());
    }

    /** Requesting a nonexistent argument invalidates binding even with both indices at their exact limits. */
    @Test
    void caughtMissingArgumentStillRejectsBinding() {
        var scalar = new ArgumentCursor(List.of(), List.of(), factory);
        assertThrows(IllegalArgumentException.class, () -> scalar.bind(args -> {
            assertThrows(IllegalArgumentException.class, () -> args.next(HubCodecs.text()));
            return true;
        }));
        var upload = new ArgumentCursor(List.of(), List.of(), factory);
        assertThrows(IllegalArgumentException.class, () -> upload.bind(args -> {
            assertThrows(IllegalArgumentException.class, () -> args.upload(HubCodecs.text()));
            return true;
        }));
    }

    /** A retained cursor cannot consume a scalar on a different worker even while decoding is still active. */
    @Test
    void cursorIsScopedToSynchronousDecode() {
        var cursor = new ArgumentCursor(List.of(new HubValue.Text("mine")), List.of(), factory);
        try (var worker = Executors.newSingleThreadExecutor()) {
            var bound = cursor.bind(args -> {
                CompletableFuture.runAsync(() -> assertThrows(IllegalStateException.class,
                        () -> args.next(HubCodecs.text())), worker).orTimeout(5, TimeUnit.SECONDS).join();
                return args.next(HubCodecs.text());
            });
            assertEquals("mine", bound.arguments());
        }
    }

    /** Nested binding cannot validate the same upload list twice or steal activation from the outer callback. */
    @Test
    void cursorCanOnlyBindOnce() {
        var cursor = new ArgumentCursor(List.of(), List.of("a"), factory);
        var result = cursor.bind(args -> {
            var upload = args.upload(HubCodecs.text());
            assertThrows(IllegalStateException.class, () -> cursor.bind(other -> true));
            assertThrows(IllegalStateException.class, () -> upload.subscribe(new Probe()));
            return upload;
        });
        assertThrows(IllegalStateException.class, () -> cursor.bind(other -> true));
        assertEquals(1, result.uploads().size());
        result.uploads().getFirst().disposeProvisional();
        assertEquals(1, releases.get());
    }

    /**
     * Stops a worker in the application codec and cancels the subscriber before decoding can commit an item.
     *
     * @throws Exception if the worker stalls or fails
     */
    @Test
    void cancelDuringDecodeSuppressesInFlightItem() throws Exception {
        var entered = new CompletableFuture<Void>();
        var resume = new CompletableFuture<Void>();
        var upload = factory.create("a", new InterceptCodec(() -> {
            entered.complete(null);
            resume.orTimeout(5, TimeUnit.SECONDS).join();
        }));
        upload.activate();
        var probe = new Probe();
        upload.subscribe(probe);
        assertTrue(upload.offer(new HubValue.Text("in flight")));
        assertTrue(upload.offer(new HubValue.Text("queued")));
        try (var worker = Executors.newSingleThreadExecutor()) {
            var drain = worker.submit(() -> probe.subscription.request(2));
            try {
                entered.get(5, TimeUnit.SECONDS);
                probe.subscription.cancel();
                assertEquals(0, upload.bufferedCount());
                assertEquals(1, releases.get());
            } finally {
                resume.complete(null);
            }
            drain.get(5, TimeUnit.SECONDS);
        }
        assertEquals(List.of(), probe.signals);
        assertFalse(upload.offer(new HubValue.Text("late")));
        assertEquals(1, releases.get());
    }

    /** A nonpositive request made during decoding terminates the upload without emitting the pending item. */
    @Test
    void invalidDemandDuringDecodeWinsBeforeDelivery() {
        var probe = new Probe();
        var upload = factory.create("a", new InterceptCodec(() -> probe.subscription.request(0)));
        upload.activate();
        upload.subscribe(probe);
        probe.subscription.request(1);
        assertTrue(upload.offer(new HubValue.Text("discard")));
        assertEquals(1, probe.signals.size());
        assertInstanceOf(IllegalArgumentException.class, probe.signals.getFirst());
        assertEquals(1, releases.get());
    }

    /** A parent abort supersedes a later item failure and retains its original terminal signal. */
    @Test
    void abortDuringDecodeSuppressesLateFailure() {
        var abort = new IllegalStateException("aborted");
        var probe = new Probe();
        var upload = factory.create("a", new InterceptCodec(() -> {
            probe.publisher.abort(abort);
            throw new IllegalArgumentException("late");
        }));
        probe.publisher = upload;
        upload.activate();
        upload.subscribe(probe);
        probe.subscription.request(1);
        assertTrue(upload.offer(new HubValue.Text("discard")));
        assertEquals(List.of(abort), probe.signals);
        assertEquals(1, releases.get());
    }

    /** Aborting an unobserved upload releases the owner even if no application ever subscribes. */
    @Test
    void abortBeforeSubscriptionReleasesOnceAndRemembersError() {
        var abort = new IllegalStateException("aborted");
        var upload = factory.create("a", HubCodecs.text());
        upload.activate();
        assertTrue(upload.offer(new HubValue.Text("drop")));
        upload.abort(abort);
        assertEquals(1, releases.get());
        assertEquals(0, upload.bufferedCount());
        var probe = new Probe();
        upload.subscribe(probe);
        assertEquals(List.of(abort), probe.signals);
        assertEquals(1, releases.get());
    }

    /** A throwing subscriber is cancelled locally, including when the failing signal is terminal. */
    @Test
    void throwingSubscriberIsCancelledAndReleasedOnEverySignal() {
        for (String signal : List.of("onSubscribe", "onNext", "onComplete", "onError")) {
            var events = new ArrayList<String>();
            var upload = new BoundedUploadPublisher<>("a", HubCodecs.text(), 2, NO_FAILURE, false,
                    () -> events.add("released"), () -> events.add("subscriber failed"));
            var probe = new Probe();
            probe.throwOn = signal;
            upload.subscribe(probe);
            switch (signal) {
                case "onNext" -> {
                    probe.subscription.request(1);
                    assertTrue(upload.offer(new HubValue.Text("one")));
                }
                case "onComplete" -> upload.complete();
                case "onError" -> upload.fail(new IllegalArgumentException("bad input"));
                default -> { /* onSubscribe already ran. */ }
            }
            assertTrue(upload.isCancelled(), signal);
            assertEquals(0, upload.bufferedCount());
            assertFalse(upload.offer(new HubValue.Text("late")));
            upload.complete();
            assertEquals(signal.equals("onSubscribe") ? 0 : 1, probe.signals.size());
            assertEquals(List.of("subscriber failed", "released"), events);
        }
    }

    /** Only a failure of the accepted subscriber belongs to the upload owner. */
    @Test
    void rejectedSubscriberCannotFailOwner() {
        var events = new ArrayList<String>();
        var upload = new BoundedUploadPublisher<>("a", HubCodecs.text(), 2, NO_FAILURE, false,
                () -> events.add("released"), () -> events.add("subscriber failed"));
        var first = new Probe();
        var duplicate = new Probe();
        duplicate.throwOn = "onError";
        upload.subscribe(first);
        upload.subscribe(duplicate);
        assertInstanceOf(IllegalStateException.class, duplicate.signals.getFirst());
        assertEquals(List.of(), events);
        upload.complete();
        assertEquals(List.of(Boolean.TRUE), first.signals);
        assertEquals(List.of("released"), events);
    }

    /** Intercepts synchronous application decoding to force a reproducible race. */
    private record InterceptCodec(Runnable intercept) implements HubCodec<String> {

        /**
         * Runs the test action before returning a decoded item.
         *
         * @param value raw text
         * @return decoded text
         */
        @Override
        public String decode(HubValue value) {
            intercept.run();
            return HubCodecs.text().decode(value);
        }

        /**
         * Encodes test text using the standard text codec.
         *
         * @param value text to encode
         * @return text wire value
         */
        @Override
        public HubValue encode(String value) {
            return HubCodecs.text().encode(value);
        }
    }

    /** Records all events after subscription in order, including unexpected terminal signals. */
    private static final class Probe implements Flow.Subscriber<String> {
        private final List<Object> signals = new ArrayList<>();
        private Flow.Subscription subscription;
        private BoundedUploadPublisher<String> publisher;
        private String throwOn;

        /**
         * Injects a failure at exactly one named signal.
         *
         * @param signal current subscriber callback
         * @throws IllegalStateException on the selected signal
         */
        private void failIfSelected(String signal) {
            if (signal.equals(throwOn)) {
                throw new IllegalStateException("private subscriber failure");
            }
        }

        /**
         * Holds the subscription for explicit demand and cancellation.
         *
         * @param subscription granted subscription
         */
        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            failIfSelected("onSubscribe");
        }

        /**
         * Records an item.
         *
         * @param item delivered text
         */
        @Override
        public void onNext(String item) {
            signals.add(item);
            failIfSelected("onNext");
        }

        /**
         * Records the original error for identity checks.
         *
         * @param error terminal failure
         */
        @Override
        public void onError(Throwable error) {
            signals.add(error);
            failIfSelected("onError");
        }

        /** Records normal completion separately from text items and errors. */
        @Override
        public void onComplete() {
            signals.add(Boolean.TRUE);
            failIfSelected("onComplete");
        }
    }
}
