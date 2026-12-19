package io.github.izuloom.korda.signalr.internal.binding;

import io.github.izuloom.korda.signalr.HubCall;
import io.github.izuloom.korda.signalr.HubCodec;
import io.github.izuloom.korda.signalr.HubValue;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.function.Function;

/**
 * Type-safe bound hub invocation ready for execution without reflection.
 */
public sealed interface BoundInvocation permits BoundInvocation.BoundMethod, BoundInvocation.BoundAction,
        BoundInvocation.BoundStream {

    /**
     * Returns the target registration that produced this bound invocation.
     *
     * @return owning target registration
     */
    TargetRegistration registration();

    /**
     * Returns the immutable list of upload publishers bound during argument decoding.
     *
     * @return bound upload publishers
     */
    List<BoundedUploadPublisher<?>> uploads();

    /**
     * Disposes all bound upload publishers if invocation admission is aborted before handler execution.
     */
    void disposeUploads();

    /**
     * Bound unary method invocation preserving its result type {@code R} and result codec.
     *
     * @param <R> result value type
     */
    final class BoundMethod<R> implements BoundInvocation {

        private final TargetRegistration registration;
        private final List<BoundedUploadPublisher<?>> uploads;
        private final Function<HubCall, CompletionStage<R>> invoker;
        private final HubCodec<R> resultCodec;

        /**
         * Creates a bound unary method invocation capturing its typed handler closure and result codec.
         *
         * @param registration owning target registration
         * @param uploads activated bound upload publishers
         * @param invoker typed invocation closure
         * @param resultCodec result codec
         */
        BoundMethod(
                TargetRegistration registration,
                List<BoundedUploadPublisher<?>> uploads,
                Function<HubCall, CompletionStage<R>> invoker,
                HubCodec<R> resultCodec) {
            this.registration = Objects.requireNonNull(registration, "registration");
            this.uploads = List.copyOf(Objects.requireNonNull(uploads, "uploads"));
            this.invoker = Objects.requireNonNull(invoker, "invoker");
            this.resultCodec = Objects.requireNonNull(resultCodec, "resultCodec");
        }

        /**
         * Returns the owning target registration.
         *
         * @return target registration
         */
        @Override
        public TargetRegistration registration() {
            return registration;
        }

        /**
         * Returns bound upload publishers.
         *
         * @return immutable list of upload publishers
         */
        @Override
        public List<BoundedUploadPublisher<?>> uploads() {
            return uploads;
        }

        /**
         * Disposes all bound upload publishers.
         */
        @Override
        public void disposeUploads() {
            for (BoundedUploadPublisher<?> upload : uploads) {
                upload.disposeProvisional();
            }
        }

        /**
         * Invokes the registered unary method handler with the bound arguments.
         *
         * @param call per-invocation context
         * @return handler completion stage
         */
        public CompletionStage<R> invoke(HubCall call) {
            Objects.requireNonNull(call, "call");
            return invoker.apply(call);
        }

        /**
         * Returns the result codec registered for this method.
         *
         * @return result codec
         */
        public HubCodec<R> resultCodec() {
            return resultCodec;
        }

        /**
         * Encodes the non-null handler result into a wire {@link HubValue}.
         *
         * @param result non-null method result
         * @return encoded non-null wire value
         */
        public HubValue encodeResult(R result) {
            Objects.requireNonNull(result, "result");
            HubValue encoded = resultCodec.encode(result);
            if (encoded == null) {
                throw new IllegalArgumentException("Result codec returned null");
            }
            return encoded;
        }
    }

    /**
     * Bound void hub action invocation.
     */
    final class BoundAction implements BoundInvocation {

        private final TargetRegistration registration;
        private final List<BoundedUploadPublisher<?>> uploads;
        private final Function<HubCall, CompletionStage<Void>> invoker;

        /**
         * Creates a bound void action invocation capturing its typed handler closure.
         *
         * @param registration owning target registration
         * @param uploads activated bound upload publishers
         * @param invoker typed invocation closure
         */
        BoundAction(
                TargetRegistration registration,
                List<BoundedUploadPublisher<?>> uploads,
                Function<HubCall, CompletionStage<Void>> invoker) {
            this.registration = Objects.requireNonNull(registration, "registration");
            this.uploads = List.copyOf(Objects.requireNonNull(uploads, "uploads"));
            this.invoker = Objects.requireNonNull(invoker, "invoker");
        }

        /**
         * Returns the owning target registration.
         *
         * @return target registration
         */
        @Override
        public TargetRegistration registration() {
            return registration;
        }

        /**
         * Returns bound upload publishers.
         *
         * @return immutable list of upload publishers
         */
        @Override
        public List<BoundedUploadPublisher<?>> uploads() {
            return uploads;
        }

        /**
         * Disposes all bound upload publishers.
         */
        @Override
        public void disposeUploads() {
            for (BoundedUploadPublisher<?> upload : uploads) {
                upload.disposeProvisional();
            }
        }

        /**
         * Invokes the registered void action handler with the bound arguments.
         *
         * @param call per-invocation context
         * @return handler completion stage
         */
        public CompletionStage<Void> invoke(HubCall call) {
            Objects.requireNonNull(call, "call");
            return invoker.apply(call);
        }
    }

    /**
     * Bound server-to-client streaming invocation preserving its item type {@code T} and item codec.
     *
     * @param <T> stream item type
     */
    final class BoundStream<T> implements BoundInvocation {

        private final TargetRegistration registration;
        private final List<BoundedUploadPublisher<?>> uploads;
        private final Function<HubCall, Flow.Publisher<T>> invoker;
        private final HubCodec<T> elementCodec;

        /**
         * Creates a bound streaming invocation capturing its typed handler closure and item codec.
         *
         * @param registration owning target registration
         * @param uploads activated bound upload publishers
         * @param invoker typed stream invocation closure
         * @param elementCodec stream item codec
         */
        BoundStream(
                TargetRegistration registration,
                List<BoundedUploadPublisher<?>> uploads,
                Function<HubCall, Flow.Publisher<T>> invoker,
                HubCodec<T> elementCodec) {
            this.registration = Objects.requireNonNull(registration, "registration");
            this.uploads = List.copyOf(Objects.requireNonNull(uploads, "uploads"));
            this.invoker = Objects.requireNonNull(invoker, "invoker");
            this.elementCodec = Objects.requireNonNull(elementCodec, "elementCodec");
        }

        /**
         * Returns the owning target registration.
         *
         * @return target registration
         */
        @Override
        public TargetRegistration registration() {
            return registration;
        }

        /**
         * Returns bound upload publishers.
         *
         * @return immutable list of upload publishers
         */
        @Override
        public List<BoundedUploadPublisher<?>> uploads() {
            return uploads;
        }

        /**
         * Disposes all bound upload publishers.
         */
        @Override
        public void disposeUploads() {
            for (BoundedUploadPublisher<?> upload : uploads) {
                upload.disposeProvisional();
            }
        }

        /**
         * Invokes the registered stream handler with the bound arguments.
         *
         * @param call per-invocation context
         * @return handler publisher
         */
        public Flow.Publisher<T> invoke(HubCall call) {
            Objects.requireNonNull(call, "call");
            return invoker.apply(call);
        }

        /**
         * Returns the item codec registered for this stream.
         *
         * @return element codec
         */
        public HubCodec<T> elementCodec() {
            return elementCodec;
        }

        /**
         * Encodes a non-null stream item into a wire {@link HubValue}.
         *
         * @param item non-null stream item
         * @return encoded non-null wire value
         */
        public HubValue encodeItem(T item) {
            Objects.requireNonNull(item, "item");
            HubValue encoded = elementCodec.encode(item);
            if (encoded == null) {
                throw new IllegalArgumentException("Stream item codec returned null");
            }
            return encoded;
        }
    }
}
