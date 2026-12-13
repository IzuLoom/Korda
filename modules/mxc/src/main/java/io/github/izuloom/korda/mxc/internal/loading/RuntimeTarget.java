package io.github.izuloom.korda.mxc.internal.loading;

import io.github.izuloom.korda.mxc.ErrorCode;
import java.util.Locale;

/** The native formats and host combinations supported by the SDK loader. */
public enum RuntimeTarget {
    /** Native runtime for GNU Linux on x86-64. */
    LINUX_X86("linux-x86_64", "x86_64-unknown-linux-gnu", "native/libmxc_ffi.so"),
    /** Native runtime for Apple Silicon macOS. */
    MACOS_ARM("macos-aarch64", "aarch64-apple-darwin", "native/libmxc_ffi.dylib"),
    /** Native runtime for x64 Windows with MSVC. */
    WINDOWS_X86("windows-x86_64", "x86_64-pc-windows-msvc", "native/mxc_ffi.dll");

    final String id;
    final String triple;
    final String library;

    /** Associates the runtime identifier with its Rust target triple and bundle relative library. */
    RuntimeTarget(String id, String triple, String library) {
        this.id = id;
        this.triple = triple;
        this.library = library;
    }

    /** Whether process and descriptor requests should use Darwin conventions.
     * @return true when the host is macOS
     */
    public static boolean isMacOs() {
        return "Mac OS X".equals(System.getProperty("os.name", ""));
    }

    /** Whether the host uses Windows native handles.
     * @return true when the host is Windows
     */
    public static boolean isWindows() {
        return System.getProperty("os.name", "").startsWith("Windows");
    }

    /**
     * Identifies the matching runtime target for the current host and rejects unsupported OS or CPU pairs.
     */
    static RuntimeTarget host() {
        String os = System.getProperty("os.name", "");
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        boolean arm = arch.equals("arm64") || arch.equals("aarch64");
        boolean x64 = arch.equals("amd64") || arch.equals("x86_64");
        if (os.equals("Linux") && x64) return LINUX_X86;
        if (isMacOs() && arm) return MACOS_ARM;
        if (isWindows() && x64) return WINDOWS_X86;
        throw LoadFailure.fail(ErrorCode.UNSUPPORTED_PLATFORM, "Unsupported MXC host: " + os + " " + arch);
    }
}
