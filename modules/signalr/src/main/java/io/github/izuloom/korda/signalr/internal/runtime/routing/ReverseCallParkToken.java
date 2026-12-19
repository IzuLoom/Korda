package io.github.izuloom.korda.signalr.internal.runtime.routing;

/**
 * Callback token bridging caller-side ordinary-slot parking and target-side reverse-invocation admission
 * without ever acquiring two session locks simultaneously.
 */
public interface ReverseCallParkToken {

    /** Shared no-op token for callers that do not hold a parkable ordinary invocation slot. */
    ReverseCallParkToken NO_OP = new ReverseCallParkToken() {
        /** Performs no action when a non-parkable caller's reverse request is admitted. */
        @Override
        public void onAdmitted() {}

        /** Performs no action when a non-parkable caller's reverse request is rejected. */
        @Override
        public void onRejected() {}
    };

    /**
     * Signals that the target session admitted the reverse invocation and queued its outbound frame,
     * committing the caller's one-shot ordinary-slot release if the caller is still active.
     */
    void onAdmitted();

    /**
     * Signals that the target session rejected the reverse invocation before admission, unwinding
     * the provisional park reservation unless another reverse request for the same caller still needs it.
     */
    void onRejected();
}
