package io.github.izuloom.korda.mxc.internal.lifetime;

import static io.github.izuloom.korda.mxc.tests.TestSupport.*;

import io.github.izuloom.korda.mxc.*;
import io.github.izuloom.korda.mxc.internal.async.HandlelessCall;
import io.github.izuloom.korda.mxc.internal.errors.NativeCleanup;
import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Controlled FFM pre-dispatch destructor rejection; no fake pointer reaches native free. */
@SuppressWarnings("restricted")
public final class ReleaseFailureSuite {
    private static final MethodHandle FREE = Linker.nativeLinker().downcallHandle(
            Linker.nativeLinker().defaultLookup().find("free").orElseThrow(), FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
    /** Prevents construction of the standalone uncertain release suite. */
    private ReleaseFailureSuite() {}
    /** Makes a controlled wrong-carrier call that must fail before reaching the native destructor. */
    private static void rejectBeforeNative(MemorySegment resource) {
        try { FREE.invokeExact((int) resource.address()); }
        catch (Throwable failure) { throw new IllegalStateException("Controlled pre-dispatch invocation rejection", failure); }
        throw new AssertionError("An intentionally wrong FFM carrier unexpectedly reached native code");
    }
    /**
     * Verifies unconfirmed cleanup retains live resources and preserves errors without retrying
     * destruction.
     */
    public static void main(String[] arguments) throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        OwnedSandbox sandbox = new OwnedSandbox(MemorySegment.ofAddress(17), value -> {
            attempts.incrementAndGet(); rejectBeforeNative(value);
        });
        MxcException failure = expect(MxcException.class, sandbox::close);
        check(NativeCleanup.unconfirmed(failure) && !sandbox.nativeResourcesReleased(), "Thrown FFM free is never confirmed as physical release");
        sandbox.close();
        check(attempts.get() == 1, "Ambiguous destructor is never retried");
        expect(IllegalStateException.class, () -> sandbox.call(value -> 0));

        ClientLifetime lifetime = new ClientLifetime(1);
        AtomicReference<MemorySegment> borrowed = new AtomicReference<>();
        HandlelessCall<Integer> call = new HandlelessCall<>(lifetime, arena -> {
            MemorySegment result = arena.allocate(8);
            borrowed.set(result);
            return NativeCleanup.withRelease(result, () -> {
                throw new MxcException(ErrorCode.MALFORMED_REQUEST, "Controlled primary failure", Optional.empty(), Optional.empty(), Optional.empty());
            }, ReleaseFailureSuite::rejectBeforeNative);
        });
        call.start();
        MxcException primary = expect(MxcException.class, call.operation()::await);
        check(primary.code() == ErrorCode.MALFORMED_REQUEST && primary.getCause() == null
                && primary.getSuppressed().length == 0 && !NativeCleanup.unconfirmed(primary),
                "Public failure preserves its typed code without exposing any internal native-resource carrier");
        eventually(() -> ResourceCounters.snapshot().controlOwners() == 0, "Failed invocation returns from its sole native owner");
        check(borrowed.get().scope().isAlive(), "Unconfirmed owned result keeps its confined arena alive");
        check(lifetime.activeAdmissions() == 1 && !call.operation().cleanup().toCompletableFuture().isDone(),
                "Unconfirmed result keeps admission and physical cleanup pending");
        check(expect(MxcException.class, () -> lifetime.admit(() -> {})).code() == ErrorCode.RESOURCE_LIMIT,
                "Unreleased result cannot silently free an admission slot");
        var cleanup = lifetime.closeAsync();
        check(expect(MxcCleanupException.class, () -> CloseSupport.await(cleanup, Duration.ofMillis(10))).code() == ErrorCode.CLEANUP_TIMEOUT,
                "Bounded close reports pending ownership instead of false success");

        ClientLifetime queryClient = new ClientLifetime(1);
        var query = queryClient.query();
        query.retainUnreleased(failure); query.close(); query.close();
        check(queryClient.activeQueries() == 1, "Unconfirmed query result is strongly retained after caller return");
        expect(MxcCleanupException.class, () -> CloseSupport.await(queryClient.closeAsync(), Duration.ofMillis(10)));
        check(ResourceCounters.snapshot().liveHandles() == 1, "Controlled fake handle remains counted as unconfirmed until this isolated test process exits");
        Error disabled = new SuppressionDisabledError();
        NativeCleanup.Unconfirmed carrier = expect(NativeCleanup.Unconfirmed.class, () -> NativeCleanup.withRelease(
                MemorySegment.ofAddress(19), () -> { throw disabled; }, ReleaseFailureSuite::rejectBeforeNative));
        check(carrier.getCause() == disabled && NativeCleanup.unconfirmed(carrier) && disabled.getSuppressed().length == 0,
                "Suppression-disabled primary cannot discard native cleanup evidence");
        passed("Controlled unconfirmed native release and retained cleanup");
    }
    /** Models a VM style failure that disallows suppressed exceptions and writable stack traces. */
    private static final class SuppressionDisabledError extends Error {
        private static final long serialVersionUID = 1L;
        /** Creates the controlled failure without allocating suppression or stack trace state. */
        SuppressionDisabledError() { super("Controlled VM-style error with suppression disabled", null, false, false); }
    }
}
