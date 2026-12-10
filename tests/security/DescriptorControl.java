package io.github.izuloom.korda.mxc.internal.io;

import java.io.IOException;
import java.lang.foreign.Arena;

/** Prepare a close-on-exec control for a disposable, already accessible public file. */
public final class DescriptorControl {
    private DescriptorControl() {}

    public static void closeOnExec(int descriptor) throws IOException {
        try (Arena arena = Arena.ofConfined(); Posix posix = new Posix(arena)) {
            posix.configure(descriptor);
        }
    }
}
