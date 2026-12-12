package io.github.izuloom.korda.mxc.internal.loading;

import java.lang.foreign.Arena;
import java.lang.foreign.SymbolLookup;
import java.nio.file.Path;

/** Isolates generated ABI conformance from the separately tested product loader. */
@SuppressWarnings("restricted")
public final class NativeLibrary {
    private NativeLibrary() {}
    private static final class Holder {
        private static final SymbolLookup LOOKUP = load();
        private static SymbolLookup load() {
            if (!NativeLibrary.class.getModule().isNativeAccessEnabled()) {
                throw new IllegalStateException("ABI fixture requires explicit native access");
            }
            Path path = Path.of(System.getProperty("korda.abi.fixture.library"));
            if (!path.isAbsolute()) {
                throw new IllegalArgumentException("ABI fixture library must be absolute");
            }
            return SymbolLookup.libraryLookup(path, Arena.global());
        }
    }
    public static SymbolLookup lookup() {
        return Holder.LOOKUP;
    }
}
