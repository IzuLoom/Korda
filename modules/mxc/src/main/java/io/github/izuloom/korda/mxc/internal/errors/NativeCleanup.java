package io.github.izuloom.korda.mxc.internal.errors;

import io.github.izuloom.korda.mxc.ErrorCode;
import io.github.izuloom.korda.mxc.ExecutionResult;
import io.github.izuloom.korda.mxc.MxcException;
import io.github.izuloom.korda.mxc.NativeErrorDetail;
import java.lang.foreign.MemorySegment;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** A void FFM destructor must return normally before physical release is confirmed. */
public final class NativeCleanup {
    /** Prevents construction of the native release utility. */
    private NativeCleanup() {}

    /** Invokes a native destructor and retains the resource if release cannot be confirmed. */
    public static void release(MemorySegment resource, Consumer<MemorySegment> destructor) {
        try { destructor.accept(resource); }
        catch (Unconfirmed failure) { throw failure; }
        catch (Throwable failure) { throw new Unconfirmed(resource, failure); }
    }

    /**
     * Runs the body and always attempts release. Retains the original failure if release is unconfirmed.
     */
    public static <T> T withRelease(MemorySegment resource, Supplier<T> body, Consumer<MemorySegment> destructor) {
        Throwable primary = null;
        try { return body.get(); }
        // Native Image emits allocation-exception edges for an explicit OutOfMemoryError
        // handler. It must cover the body while this resource is owned.
        catch (OutOfMemoryError exhausted) { primary = exhausted; throw exhausted; }
        catch (Throwable failure) { primary = failure; throw failure; }
        finally {
            try { release(resource, destructor); }
            catch (Unconfirmed cleanup) {
                throw cleanup.withPrimary(primary);
            }
        }
    }

    /** A cleanup carrier is authoritative even when the original Throwable disables suppression. */
    public static RuntimeException combine(Throwable primary, Throwable cleanup) {
        if (cleanup instanceof Unconfirmed unconfirmed) return unconfirmed.withPrimary(primary);
        if (primary == cleanup) return propagate(primary);
        primary.addSuppressed(cleanup);
        return propagate(primary);
    }
    /** Preserves unchecked failures or represents a checked failure as an internal cleanup error. */
    private static RuntimeException propagate(Throwable failure) {
        if (failure instanceof RuntimeException runtime) return runtime;
        if (failure instanceof Error error) throw error;
        return new MxcException(ErrorCode.INTERNAL_ERROR, "MXC operation failed during cleanup",
                Optional.empty(), Optional.empty(), Optional.of(failure));
    }

    /** Called only after the internal owner has retained every unconfirmed resource. */
    public static MxcException detachedFailure(Throwable failure) {
        if (failure instanceof MxcException typed) {
            return new MxcException(typed.code(), "MXC native resource release could not be confirmed",
                    typed.nativeDetail(), typed.partialResult(), Optional.empty());
        }
        return new MxcException(ErrorCode.INTERNAL_ERROR, "MXC native resource release could not be confirmed",
                Optional.empty(), Optional.empty(), Optional.empty());
    }

    /**
     * Tests whether a failure reports unconfirmed native release and keeps the retained resource
     * reachable.
     */
    public static boolean unconfirmed(Throwable failure) { return unconfirmed(failure, 0); }
    /** Searches causes and suppressed failures for an unconfirmed release within a bounded depth. */
    private static boolean unconfirmed(Throwable failure, int depth) {
        if (failure instanceof Unconfirmed value) { value.keepAlive(); return true; }
        if (failure == null || depth >= 8) return false;
        for (Throwable suppressed : failure.getSuppressed()) if (unconfirmed(suppressed, depth + 1)) return true;
        return unconfirmed(failure.getCause(), depth + 1);
    }

    /** The owner retains this record; its raw resource/cause never enter default diagnostics. */
    public static final class Unconfirmed extends MxcException {
        private static final long serialVersionUID = 1L;
        private final transient MemorySegment resource;
        private final transient Throwable invocationFailure;
        private transient volatile Throwable primaryFailure;
        /** Records the resource whose destruction could not be confirmed and the destructor failure. */
        private Unconfirmed(MemorySegment resource, Throwable cause) {
            super(ErrorCode.INTERNAL_ERROR, "MXC native resource release could not be confirmed",
                    Optional.empty(), Optional.empty(), Optional.empty());
            this.resource = resource;
            this.invocationFailure = cause;
        }
        /** Keeps the unreleased resource and destructor failure reachable during inspection. */
        private void keepAlive() {
            java.lang.ref.Reference.reachabilityFence(resource);
            java.lang.ref.Reference.reachabilityFence(invocationFailure);
        }
        /** Associates the original operation failure with this cleanup failure. */
        private Unconfirmed withPrimary(Throwable primary) {
            if (primary != null && primary != this) primaryFailure = primary;
            return this;
        }
        /** Returns the original operation failure when one preceded the cleanup failure. */
        @Override public synchronized @org.jspecify.annotations.Nullable Throwable getCause() { return primaryFailure; }
        /** Preserves the operation's error code when it supplied structured MXC details. */
        @Override public ErrorCode code() {
            return primaryFailure instanceof MxcException original ? original.code() : super.code();
        }
        /** Preserves the native details of the original operation failure, when present. */
        @Override public Optional<NativeErrorDetail> nativeDetail() {
            return primaryFailure instanceof MxcException original ? original.nativeDetail() : super.nativeDetail();
        }
        /** Preserves any partial execution result from the original operation failure. */
        @Override public Optional<ExecutionResult> partialResult() {
            return primaryFailure instanceof MxcException original ? original.partialResult() : super.partialResult();
        }
    }
}
