package io.github.izuloom.korda.mxc.internal.io;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.util.concurrent.locks.LockSupport;
import static java.lang.foreign.MemorySegment.NULL;
import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** Win32 byte pipes transferred by MXC. Each synchronous handle has one Java IO owner. */
@SuppressWarnings("restricted")
final class WindowsPipes extends PipeIo {
    private static final int PIPE_NOWAIT = 1, HANDLE_FLAG_INHERIT = 1;
    private static final int ERROR_BROKEN_PIPE = 109, ERROR_NO_DATA = 232, ERROR_PIPE_NOT_CONNECTED = 233;
    private static final int WRITE_CHUNK = 4096;
    private static final Linker LINKER = Linker.nativeLinker();
    private static final SymbolLookup KERNEL = SymbolLookup.libraryLookup("kernel32.dll", Arena.global());
    private static final Linker.Option LAST_ERROR = Linker.Option.captureCallState("GetLastError");
    private static final MemoryLayout CAPTURE = Linker.Option.captureStateLayout();
    private static final long ERROR_OFFSET = CAPTURE.byteOffset(MemoryLayout.PathElement.groupElement("GetLastError"));
    private static final MethodHandle SET_MODE = bind("SetNamedPipeHandleState",
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS));
    private static final MethodHandle SET_INFORMATION = bind("SetHandleInformation",
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT));
    private static final MethodHandle PEEK = bind("PeekNamedPipe",
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS, ADDRESS));
    private static final FunctionDescriptor TRANSFER = FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT,
            ADDRESS, ADDRESS);
    private static final MethodHandle READ = bind("ReadFile", TRANSFER);
    private static final MethodHandle WRITE = bind("WriteFile", TRANSFER);

    private final MemorySegment errorState;
    private final MemorySegment mode;
    private final MemorySegment bytesTransferred;
    private final MemorySegment[] handles = new MemorySegment[3];
    private final int[] interests = new int[3];

    WindowsPipes(Arena arena, long[] descriptors) {
        super(arena, descriptors);
        errorState = arena.allocate(CAPTURE);
        mode = arena.allocateFrom(JAVA_INT, PIPE_NOWAIT);
        bytesTransferred = arena.allocate(JAVA_INT);
    }

    @Override void configureEndpoint(int index) throws IOException {
        MemorySegment handle = MemorySegment.ofAddress(descriptors[index]);
        try {
            check((int) SET_INFORMATION.invokeExact(errorState, handle, HANDLE_FLAG_INHERIT, 0), "SetHandleInformation");
            check((int) SET_MODE.invokeExact(errorState, handle, mode, NULL, NULL), "SetNamedPipeHandleState");
            handles[index] = handle;
        } catch (Throwable failure) {
            throw io(failure);
        }
    }

    @Override void interest(int slot, int index) { interests[slot] = index; }
    @Override boolean await(int count) { return count > 0; }

    @Override int events(int slot) throws IOException {
        int index = interests[slot];
        if (index == 0) return READY;
        MemorySegment handle = handles[index];
        try {
            int result = (int) PEEK.invokeExact(errorState, handle, NULL, 0, NULL, bytesTransferred, NULL);
            if (result != 0) return bytesTransferred.get(JAVA_INT, 0) != 0 ? READY | READABLE : 0;
            if (disconnected()) return READY;
            return error() == ERROR_NO_DATA ? 0 : INVALID;
        } catch (Throwable failure) {
            throw io(failure);
        }
    }

    @Override long readEndpoint(int index, int maximum) throws IOException {
        long count = transfer(READ, handles[index], maximum);
        return count < 0 && disconnected() ? 0 : count;
    }

    @Override long writeInput(int length) throws IOException {
        int offered = Math.min(length, WRITE_CHUNK);
        for (;;) {
            long count = transfer(WRITE, handles[0], offered);
            // A pipe can have a smaller buffer than the offered write.
            // Retry with a smaller prefix before polling the other streams.
            if (count != 0 || offered == 1) return count;
            offered /= 2;
        }
    }

    private long transfer(MethodHandle operation, MemorySegment handle, int count) throws IOException {
        try {
            int result = (int) operation.invokeExact(errorState, handle, buffer, count, bytesTransferred, NULL);
            return result == 0 ? -1 : Integer.toUnsignedLong(bytesTransferred.get(JAVA_INT, 0));
        } catch (Throwable failure) {
            throw io(failure);
        }
    }

    @Override boolean retry(boolean writing) { return !writing && error() == ERROR_NO_DATA; }
    @Override String errorDetail() { return "Win32 error " + error(); }
    @Override String readinessFailure() { return "PeekNamedPipe failed with " + errorDetail(); }
    @Override void idle() { LockSupport.parkNanos(20_000_000); }

    private boolean disconnected() {
        int error = error();
        return error == ERROR_BROKEN_PIPE || error == ERROR_PIPE_NOT_CONNECTED;
    }
    private int error() { return errorState.get(JAVA_INT, ERROR_OFFSET); }
    private void check(int result, String operation) throws IOException {
        if (result == 0) throw new IOException(operation + " failed with " + errorDetail());
    }
    private static MethodHandle bind(String symbol, FunctionDescriptor descriptor) {
        return LINKER.downcallHandle(KERNEL.find(symbol).orElseThrow(), descriptor, LAST_ERROR);
    }
    private static IOException io(Throwable failure) {
        if (failure instanceof OutOfMemoryError error) throw error;
        return failure instanceof IOException error ? error : new IOException("Win32 pipe operation failed", failure);
    }
}
