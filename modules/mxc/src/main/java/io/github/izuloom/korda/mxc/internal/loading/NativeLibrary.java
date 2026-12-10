package io.github.izuloom.korda.mxc.internal.loading;

import io.github.izuloom.korda.mxc.ErrorCode;
import io.github.izuloom.korda.mxc.MxcException;
import io.github.izuloom.korda.mxc.RuntimeInfo;
import io.github.izuloom.korda.mxc.internal.spi.CohortIdentity;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import java.util.UUID;

/** Internal process-lifetime native lookup; this package is not exported. */
@SuppressWarnings("restricted")
public final class NativeLibrary {
    private static final String CLAIM = "io.github.izuloom.korda.mxc.loader.claim.v1";
    private static final String OWNER = UUID.randomUUID().toString();
    private static SymbolLookup symbols;
    private static RuntimeInfo info;
    private static MxcException loadFailure;
    private static Properties claimedProperties;
    private static String claimedValue;

    private NativeLibrary() {}

    /** Return the immutable generated cohort without a native lookup or extraction.
     * @return the SDK, upstream, ABI and schema identities
     */
    public static CohortIdentity cohort() {
        return new CohortIdentity(RuntimeExpectations.SDK_VERSION, RuntimeExpectations.UPSTREAM_COMMIT,
                RuntimeExpectations.ABI_SHA256, RuntimeExpectations.SCHEMA_SHA256);
    }

    /** Resolve the selected verified runtime once for this defining SDK class.
     * @param runtimeDirectory an optional already expanded administrator-provided bundle
     * @return immutable copied runtime diagnostics
     */
    public static synchronized RuntimeInfo initialize(Optional<Path> runtimeDirectory) {
        Objects.requireNonNull(runtimeDirectory, "runtimeDirectory");
        String runtimeId = runtimeId();
        checkAccess();
        if (loadFailure != null) throw loadFailure;
        if (symbols != null) {
            checkClaim();
            LoadFailure.require(info.runtimeId().equals(runtimeId), "The process already loaded another runtime cohort");
            if (runtimeDirectory.isPresent()) verifyOverride(runtimeDirectory.orElseThrow(), runtimeId);
            return info;
        }
        long uid = effectiveUidAndCheckLibc("0.0");
        RuntimeManifest manifest;
        Path root;
        try {
            if (runtimeDirectory.isPresent()) {
                root = runtimeDirectory.orElseThrow();
                manifest = RuntimeLocator.externalManifest(root, runtimeId, uid);
                effectiveUidAndCheckLibc(manifest.minimumLibc());
                RuntimeLocator.verify(root, manifest, uid, true);
            } else {
                manifest = RuntimeLocator.embedded(runtimeId);
                effectiveUidAndCheckLibc(manifest.minimumLibc());
                root = RuntimeLocator.cache(manifest, uid);
                RuntimeLocator.verify(root, manifest, uid, false);
            }
        } catch (IOException | UnsupportedOperationException error) {
            throw LoadFailure.fail(ErrorCode.IO_ERROR, "Cannot verify or extract the private MXC runtime; check cache ownership, permissions and mount policy", error);
        }
        Path library = root.resolve("native/libmxc_ffi.so").toAbsolutePath();
        claim(runtimeId, manifest.digest());
        try {
            SymbolLookup lookup = SymbolLookup.libraryLookup(library, Arena.global());
            for (String name : RuntimeExpectations.REQUIRED_SYMBOLS)
                LoadFailure.require(lookup.find(name).isPresent(), "MXC runtime is missing a required ABI symbol: " + name);
            for (String name : RuntimeExpectations.TEST_SYMBOLS)
                LoadFailure.require(lookup.find(name).isEmpty(), "MXC production runtime exposes a test-only ABI symbol: " + name);
            var versionHandle = Linker.nativeLinker().downcallHandle(lookup.find("mxc_version").orElseThrow(),
                    FunctionDescriptor.of(ValueLayout.ADDRESS));
            MemorySegment versionAddress = (MemorySegment) versionHandle.invokeExact();
            LoadFailure.require(!versionAddress.equals(MemorySegment.NULL), "MXC returned a null version pointer");
            String version = versionAddress.reinterpret(256).getString(0);
            LoadFailure.require(version.equals(RuntimeExpectations.NATIVE_VERSION), "MXC native version differs from the compiled cohort");
            RuntimeInfo resolved = new RuntimeInfo(RuntimeExpectations.SDK_VERSION, version,
                    RuntimeExpectations.UPSTREAM_COMMIT, RuntimeExpectations.ABI_SHA256, runtimeId,
                    manifest.targetTriple(), library, "runtime".equals(System.getProperty("org.graalvm.nativeimage.imagecode")));
            symbols = lookup;
            info = resolved;
            return resolved;
        } catch (Throwable error) {
            loadFailure = error instanceof MxcException exception ? exception
                    : LoadFailure.fail(ErrorCode.RUNTIME_MISMATCH,
                    "Verified MXC library could not be loaded; check its ELF dependencies and executable-mapping mount policy", error);
            throw loadFailure;
        }
    }

    /** The sole symbol lookup used by generated MXC bindings.
     * @return a verified process-lifetime lookup
     */
    public static synchronized SymbolLookup lookup() {
        if (symbols == null) initialize(Optional.empty());
        checkClaim();
        return symbols;
    }

    /** Read cached native diagnostics, initializing the default runtime if necessary.
     * @return copied runtime information
     */
    public static synchronized RuntimeInfo runtimeInfo() {
        if (info == null) initialize(Optional.empty());
        return info;
    }

    private static void verifyOverride(Path root, String runtimeId) {
        try {
            long uid = effectiveUidAndCheckLibc("0.0");
            RuntimeManifest override = RuntimeLocator.externalManifest(root, runtimeId, uid);
            effectiveUidAndCheckLibc(override.minimumLibc());
            RuntimeLocator.verify(root, override, uid, true);
            LoadFailure.require(override.digest().equals(RuntimeExpectations.MANIFEST_SHA256.get(info.runtimeId())),
                    "External runtime differs from the already loaded cohort");
        } catch (IOException | UnsupportedOperationException error) {
            throw LoadFailure.fail(ErrorCode.IO_ERROR, "Cannot verify the explicit MXC runtime directory", error);
        }
    }

    private static void checkAccess() {
        Module module = NativeLibrary.class.getModule();
        if (!module.isNativeAccessEnabled()) {
            String target = module.isNamed() ? module.getName() : "ALL-UNNAMED";
            throw LoadFailure.fail(ErrorCode.NATIVE_ACCESS_DENIED, "Enable native access for the SDK with --enable-native-access=" + target);
        }
    }

    private static String runtimeId() {
        if (!System.getProperty("os.name", "").equals("Linux"))
            throw LoadFailure.fail(ErrorCode.UNSUPPORTED_PLATFORM, "This SDK cohort supports GNU/Linux only");
        return switch (System.getProperty("os.arch", "").toLowerCase(Locale.ROOT)) {
            case "amd64", "x86_64" -> "linux-x86_64";
            case "arm64", "aarch64" -> "linux-aarch64";
            default -> throw LoadFailure.fail(ErrorCode.UNSUPPORTED_PLATFORM, "This SDK cohort requires Linux x86_64 or AArch64");
        };
    }

    private static long effectiveUidAndCheckLibc(String minimum) {
        try {
            Linker linker = Linker.nativeLinker();
            SymbolLookup libc = linker.defaultLookup();
            MemorySegment versionSymbol = libc.find("gnu_get_libc_version").orElseThrow(
                    () -> LoadFailure.fail(ErrorCode.UNSUPPORTED_PLATFORM, "This runtime requires GNU glibc"));
            var versionHandle = linker.downcallHandle(versionSymbol, FunctionDescriptor.of(ValueLayout.ADDRESS));
            MemorySegment version = (MemorySegment) versionHandle.invokeExact();
            String[] parts = version.reinterpret(128).getString(0).split("\\.");
            String[] required = minimum.split("\\.");
            for (int index = 0; index < Math.max(parts.length, required.length); index++) {
                int actualPart = index < parts.length ? Integer.parseInt(parts[index]) : 0;
                int neededPart = index < required.length ? Integer.parseInt(required[index]) : 0;
                if (actualPart > neededPart) break;
                if (actualPart < neededPart)
                    throw LoadFailure.fail(ErrorCode.UNSUPPORTED_PLATFORM, "This native binary requires GNU glibc " + minimum + " or newer");
            }
            var uidHandle = linker.downcallHandle(libc.find("geteuid").orElseThrow(), FunctionDescriptor.of(ValueLayout.JAVA_INT));
            return Integer.toUnsignedLong((int) uidHandle.invokeExact());
        } catch (MxcException error) {
            throw error;
        } catch (Throwable error) {
            throw LoadFailure.fail(ErrorCode.UNSUPPORTED_PLATFORM, "Cannot establish Linux libc and effective UID prerequisites", error);
        }
    }

    private static void claim(String runtimeId, String manifestDigest) {
        Properties properties = System.getProperties();
        String wanted = "v1:" + OWNER + ":" + runtimeId + ":" + manifestDigest;
        synchronized (properties) {
            Object previous = properties.get(CLAIM);
            LoadFailure.require(previous == null || previous instanceof String value && value.equals(wanted),
                    "Another SDK definition or incompatible runtime owns this process; delegate SDK classes to one parent classloader");
            if (previous == null) properties.put(CLAIM, wanted);
            claimedProperties = properties;
            claimedValue = wanted;
        }
    }

    private static void checkClaim() {
        Properties properties = System.getProperties();
        synchronized (properties) {
            LoadFailure.require(properties == claimedProperties && claimedValue != null && claimedValue.equals(properties.get(CLAIM)),
                    "The process MXC loader claim was replaced or removed");
        }
    }
}
