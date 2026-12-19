package io.github.izuloom.korda.signalr.internal.binding;

import io.github.izuloom.korda.signalr.HubCall;
import io.github.izuloom.korda.signalr.HubCodec;
import io.github.izuloom.korda.signalr.HubValue;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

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

        /**
         * Creates a bound unary method invocation stub.
         */
        BoundMethod() {
            throw new UnsupportedOperationException("Not yet implemented");
        }

        /**
         * Returns the owning target registration.
         *
         * @return target registration
         */
        @Override
        public TargetRegistration registration() {
            throw new UnsupportedOperationException("Not yet implemented");
        }

        /**
         * Returns bound upload publishers.
         *
         * @return upload publishers
         */
        @Override
        public List<BoundedUploadPublisher<?>> uploads() {
            throw new UnsupportedOperationException("Not yet implemented");
        }

        /**
         * Disposes bound upload publishers.
         */
        @Override
        public void disposeUploads() {
            throw new UnsupportedOperationException("Not yet implemented");
        }

        /**
         * Invokes the registered unary method handler with the bound arguments.
         *
         * @param call per-invocation context
         * @return handler completion stage
         */
        public CompletionStage<R> invoke(HubCall call) {
            throw new UnsupportedOperationException("Not yet implemented");
        }

        /**
         * Returns the result codec registered for this method.
         *
         * @return result codec
         */
        public HubCodec<R> resultCodec() {
            throw new UnsupportedOperationException("Not yet implemented");
        }

        /**
         * Encodes the non-null handler result into a wire {@link HubValue}.
         *
         * @param result non-null method result
         * @return encoded non-null wire value
         */
        public HubValue encodeResult(R result) {
            throw new UnsupportedOperationException("Not yet implemented");
        }
    }

    /**
     * Bound void hub action invocation.
     */
    final class BoundAction implements BoundInvocation {

        /**
         * Creates a bound action invocation stub.
         */
        BoundAction() {
            throw new UnsupportedOperationException("Not yet implemented");
        }

        /**
         * Returns the owning target registration.
         *
         * @return target registration
         */
        @Override
        public TargetRegistration registration() {
            throw new UnsupportedOperationException("Not yet implemented");
        }

        /**
         * Returns bound upload publishers.
         *
         * @return upload publishers
         */
        @Override
        public List<BoundedUploadPublisher<?>> uploads() {
            throw new UnsupportedOperationException("Not yet implemented");
        }

        /**
         * Disposes bound upload publishers.
         */
        @Override
        public void disposeUploads() {
            throw new UnsupportedOperationException("Not yet implemented");
        }

        /**
         * Invokes the registered void action handler with the bound arguments.
         *
         * @param call per-invocation context
         * @return handler completion stage
         */
        public CompletionStage<Void> invoke(HubCall call) {
            throw new UnsupportedOperationException("Not yet implemented");
        }
    }

    /**
     * Bound server-to-client streaming invocation preserving its item type {@code T} and item codec.
     *
     * @param <T> stream item type
     */
    final class BoundStream<T> implements BoundInvocation {

        /**
         * Creates a bound streaming invocation stub.
         */
        BoundStream() {
            throw new UnsupportedOperationException("Not yet implemented");
        }

        /**
         * Returns the owning target registration.
         *
         * @return target registration
         */
        @Override
        public TargetRegistration registration() {
            throw new UnsupportedOperationException("Not yet implemented");
        }

        /**
         * Returns bound upload publishers.
         *
         * @return upload publishers
         */
        @Override
        public List<BoundedUploadPublisher<?>> uploads() {
            throw new UnsupportedOperationException("Not yet implemented");
        }

        /**
         * Disposes bound upload publishers.
         */
        @Override
        public void disposeUploads() {
            throw new UnsupportedOperationException("Not yet implemented");
        }

        /**
         * Invokes the registered stream handler with the bound arguments.
         *
         * @param call per-invocation context
         * @return handler publisher
         */
        public Flow.Publisher<T> invoke(HubCall call) {
            throw new UnsupportedOperationException("Not yet implemented");
        }

        /**
         * Returns the item codec registered for this stream.
         *
         * @return element codec
         */
        public HubCodec<T> elementCodec() {
            throw new UnsupportedOperationException("Not yet implemented");
        }

        /**
         * Encodes a non-null stream item into a wire {@link HubValue}.
         *
         * @param item non-null stream item
         * @return encoded non-null wire value
         */
        public HubValue encodeItem(T item) {
            throw new UnsupportedOperationException("Not yet implemented");
        }
    }
}
