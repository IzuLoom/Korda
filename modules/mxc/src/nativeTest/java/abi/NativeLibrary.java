package io.github.izuloom.korda.mxc.internal.loading;

import java.lang.foreign.Arena;
import java.lang.foreign.SymbolLookup;
import java.nio.file.Path;

/** Isolates generated ABI verification from the separately tested SDK resource loader. */
@SuppressWarnings("restricted")
public final class NativeLibrary {
    /** Prevents construction of the test symbol lookup. */
    private NativeLibrary() {}

    /** Resolves the matching-host fixture's symbols when the binding first uses them. */
    private static final class Holder {
        private static final SymbolLookup LOOKUP = load();

        /** Opens the explicit matching-host native build. */
        private static SymbolLookup load() {
            Path path = Path.of(System.getProperty("korda.abi.fixture.library"));
            if (!NativeLibrary.class.getModule().isNativeAccessEnabled() || !path.isAbsolute()) {
                throw new IllegalStateException("ABI fixture requires native access and an absolute library path");
            }
            return SymbolLookup.libraryLookup(path, Arena.global());
        }
    }

    /** Exposes the test library symbols to the actual generated binding. */
    public static SymbolLookup lookup() {
        return Holder.LOOKUP;
    }
}
