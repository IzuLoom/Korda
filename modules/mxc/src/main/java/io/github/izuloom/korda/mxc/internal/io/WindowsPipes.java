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
    /** Win32 constants for nonblocking named pipes and handle inheritance control. */
    private static final int PIPE_NOWAIT = 1, HANDLE_FLAG_INHERIT = 1;
    /** Win32 error codes used to recognize pipe EOF and retryable empty reads. */
    private static final int ERROR_BROKEN_PIPE = 109, ERROR_NO_DATA = 232, ERROR_PIPE_NOT_CONNECTED = 233;
    /** Maximum bytes offered by one nonblocking Windows write. */
    private static final int WRITE_CHUNK = 4096;
    /** Foreign linker for Win32 pipe and handle calls. */
    private static final Linker LINKER = Linker.nativeLinker();
    /** Kernel32 symbol lookup with process lifetime. */
    private static final SymbolLookup KERNEL = SymbolLookup.libraryLookup("kernel32.dll", Arena.global());
    /** Downcall option that records the Win32 error immediately after the call. */
    private static final Linker.Option LAST_ERROR = Linker.Option.captureCallState("GetLastError");
    /** Layout of scratch storage for the captured Win32 call state. */
    private static final MemoryLayout CAPTURE = Linker.Option.captureStateLayout();
    /** Byte position of the last Win32 error in captured call state. */
    private static final long ERROR_OFFSET = CAPTURE.byteOffset(MemoryLayout.PathElement.groupElement("GetLastError"));
    /** Switches the named pipe handle to nonblocking mode. */
    private static final MethodHandle SET_MODE = bind("SetNamedPipeHandleState",
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS));
    /** Updates the endpoint handle's inheritance flag. */
    private static final MethodHandle SET_INFORMATION = bind("SetHandleInformation",
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT));
    /** Inspects readable bytes without consuming them. */
    private static final MethodHandle PEEK = bind("PeekNamedPipe",
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS, ADDRESS));
    /** Shared ABI descriptor for Win32 ReadFile and WriteFile. */
    private static final FunctionDescriptor TRANSFER = FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT,
            ADDRESS, ADDRESS);
    /** Reads bytes from a Windows pipe into the transfer buffer. */
    private static final MethodHandle READ = bind("ReadFile", TRANSFER);
    /** Offers transfer buffer bytes to a Windows pipe. */
    private static final MethodHandle WRITE = bind("WriteFile", TRANSFER);

    private final MemorySegment errorState;
    private final MemorySegment mode;
    private final MemorySegment bytesTransferred;
    private final MemorySegment[] handles = new MemorySegment[3];
    private final int[] interests = new int[3];

    /** Allocates Windows handle state, nonblocking mode and transfer count for the owner. */
    WindowsPipes(Arena arena, long[] descriptors) {
        super(arena, descriptors);
        errorState = arena.allocate(CAPTURE);
        mode = arena.allocateFrom(JAVA_INT, PIPE_NOWAIT);
        bytesTransferred = arena.allocate(JAVA_INT);
    }

    /** Prevents handle inheritance and switches a transferred pipe handle to nonblocking mode. */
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

    /** Remembers the endpoint associated with the requested readiness slot. */
    @Override void interest(int slot, int index) { interests[slot] = index; }
    /** Indicates whether there are endpoint interests to probe without blocking on Windows. */
    @Override boolean await(int count) { return count > 0; }

    /** Probes an output pipe for readable data or disconnect while allowing stdin to attempt a write. */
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

    /** Reads a pipe and maps normal disconnect errors to EOF. */
    @Override long readEndpoint(int index, int maximum) throws IOException {
        long count = transfer(READ, handles[index], maximum);
        return count < 0 && disconnected() ? 0 : count;
    }

    /** Offers a bounded stdin chunk, trying smaller chunks if a full pipe reports no progress. */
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

    /** Invokes a Win32 pipe transfer, returning a byte count or minus one when the call fails. */
    private long transfer(MethodHandle operation, MemorySegment handle, int count) throws IOException {
        try {
            int result = (int) operation.invokeExact(errorState, handle, buffer, count, bytesTransferred, NULL);
            return result == 0 ? -1 : Integer.toUnsignedLong(bytesTransferred.get(JAVA_INT, 0));
        } catch (Throwable failure) {
            throw io(failure);
        }
    }

    /** Allows the reader to retry an empty nonblocking pipe. */
    @Override boolean retry(boolean writing) { return !writing && error() == ERROR_NO_DATA; }
    /** Formats the last Win32 error captured by a native call. */
    @Override String errorDetail() { return "Win32 error " + error(); }
    /** Describes a failed readiness probe with its captured Win32 error. */
    @Override String readinessFailure() { return "PeekNamedPipe failed with " + errorDetail(); }
    /** Pauses the owner briefly when scanning Windows endpoints made no progress. */
    @Override void idle() { LockSupport.parkNanos(20_000_000); }

    /** Checks whether the pipe peer has disconnected based on the captured Win32 error. */
    private boolean disconnected() {
        int error = error();
        return error == ERROR_BROKEN_PIPE || error == ERROR_PIPE_NOT_CONNECTED;
    }
    /** Reads the captured last error from the preceding native invocation. */
    private int error() { return errorState.get(JAVA_INT, ERROR_OFFSET); }
    /** Converts a Win32 false return to an IO exception. */
    private void check(int result, String operation) throws IOException {
        if (result == 0) throw new IOException(operation + " failed with " + errorDetail());
    }
    /** Binds a kernel32 symbol and captures the last Win32 error on invocation. */
    private static MethodHandle bind(String symbol, FunctionDescriptor descriptor) {
        return LINKER.downcallHandle(KERNEL.find(symbol).orElseThrow(), descriptor, LAST_ERROR);
    }
    /** Propagates exhaustion and normalizes other Win32 transfer failures to IO exceptions. */
    private static IOException io(Throwable failure) {
        if (failure instanceof OutOfMemoryError error) throw error;
        return failure instanceof IOException error ? error : new IOException("Win32 pipe operation failed", failure);
    }
}
