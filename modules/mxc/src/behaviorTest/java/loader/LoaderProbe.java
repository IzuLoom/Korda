package acceptance.loader;

import io.github.izuloom.korda.mxc.ClientOptions;
import io.github.izuloom.korda.mxc.ErrorCode;
import io.github.izuloom.korda.mxc.Mxc;
import io.github.izuloom.korda.mxc.MxcException;
import io.github.izuloom.korda.mxc.RuntimeInfo;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclFileAttributeView;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

/** Independent public-API probe; no test loader or native override is implicit. */
public final class LoaderProbe {
    private static final String CLAIM = "io.github.izuloom.korda.mxc.loader.claim.v1";
    /** Prevents construction of the standalone packaged runtime probe. */
    private LoaderProbe() {}

    /** Dispatches the requested cache, trust, native identity or loader refusal fixture. */
    public static void main(String[] arguments) throws Exception {
        String mode = arguments.length == 0 ? "load" : arguments[0];
        if (mode.equals("fixture-write")) {
            Path file = Path.of(arguments[1]);
            var view = Files.getFileAttributeView(file, AclFileAttributeView.class);
            var original = view.getAcl();
            if (original.size() != 1) throw new AssertionError("Expected the private Windows fixture ACL");
            var writable = AclEntry.newBuilder(original.getFirst())
                    .setPermissions(EnumSet.allOf(AclEntryPermission.class)).build();
            view.setAcl(List.of(writable));
            try {
                Files.write(file, Files.readAllBytes(Path.of(arguments[2])));
            } finally {
                view.setAcl(original);
            }
            return;
        }
        if (mode.equals("claim-malformed")) System.setProperty(CLAIM, "malformed");
        if (mode.equals("claim-object")) System.getProperties().put(CLAIM, Integer.valueOf(7));
        if (mode.equals("readonly")) {
            Path cache = Path.of(System.getenv("XDG_CACHE_HOME"));
            Path probe = cache.resolve("readonly-write-control");
            boolean denied = false;
            try {
                Files.createFile(probe);
            } catch (AccessDeniedException inaccessible) {
                denied = true;
            }
            if (!denied) {
                Files.deleteIfExists(probe);
                throw new AssertionError("Read-only fixture permitted a write by the loader JVM");
            }
            System.out.println("READONLY_WRITE_DENIED");
            mode = "failure";
        }
        if (mode.equals("failure") || mode.equals("sticky")) {
            ErrorCode expected = ErrorCode.valueOf(arguments[1]);
            MxcException first = failure(expected);
            if (arguments.length > 2 && !first.getMessage().contains(arguments[2]))
                throw new AssertionError("The loader rejected this fixture at the wrong validation step", first);
            if (mode.equals("failure") && System.getProperties().containsKey(CLAIM))
                throw new AssertionError("Pre-load validation attempted a native library load", first);
            if (mode.equals("sticky")) {
                String claim = System.getProperty(CLAIM);
                if (claim == null || !claim.startsWith("v1:")) throw new AssertionError("Load attempt lost its claim");
                if (failure(expected) != first) throw new AssertionError("First load failure was not sticky");
                if (!claim.equals(System.getProperty(CLAIM))) throw new AssertionError("Claim changed after failure");
            }
            System.out.println("EXPECTED " + expected);
            return;
        }
        if (mode.equals("claim-malformed") || mode.equals("claim-object")) {
            failure(ErrorCode.RUNTIME_MISMATCH);
            System.out.println("EXPECTED RUNTIME_MISMATCH");
            return;
        }
        if (mode.equals("concurrent")) {
            try (var pool = Executors.newFixedThreadPool(16)) {
                var jobs = new ArrayList<Callable<RuntimeInfo>>();
                for (int i = 0; i < 64; i++) jobs.add(LoaderProbe::load);
                RuntimeInfo first = null;
                for (var job : pool.invokeAll(jobs)) {
                    RuntimeInfo next = job.get();
                    if (first == null) first = next;
                    else if (!first.equals(next)) throw new AssertionError("Concurrent clients loaded different cohorts");
                }
                System.out.println("CONCURRENT " + first.runtimeId());
            }
            return;
        }
        if (mode.equals("external")) {
            try (Mxc client = Mxc.create(ClientOptions.builder().runtimeDirectory(Path.of(arguments[1])).build())) {
                inspect(client.runtimeInfo());
                if (!client.runtimeInfo().libraryPath().equals(Path.of(arguments[1]).resolve("native").resolve(System.mapLibraryName("mxc_ffi"))))
                    throw new AssertionError("External runtime was not loaded in place");
            }
            return;
        }
        RuntimeInfo info = load();
        if (mode.equals("claim-replaced")) {
            System.setProperty(CLAIM, "replaced");
            failure(ErrorCode.RUNTIME_MISMATCH);
        }
        System.out.println("LOADED " + info.runtimeId() + " " + info.nativeVersion() + " " + info.libraryPath());
    }

    /** Verifies the opened runtime and its identity remaining readable after the client closes. */
    private static RuntimeInfo load() {
        Mxc client = Mxc.create();
        RuntimeInfo info;
        try (client) { info = client.runtimeInfo(); inspect(info); }
        if (!info.equals(client.runtimeInfo())) throw new AssertionError("Runtime diagnostics must survive close");
        return info;
    }

    /** Checks the pinned native cohort and the extracted library's existence and path. */
    private static void inspect(RuntimeInfo info) {
        if (!info.nativeVersion().equals("1.1.0") || !info.upstreamCommit().equals("c66201839d63cae2239db5e92f1f1d6076cf5181")
                || !info.abiFingerprint().equals("6894db95891ff6f12013d855ddefadecbc75071828a2e6af99c97a99e7e87862")
                || !info.libraryPath().isAbsolute() || !Files.isRegularFile(info.libraryPath()))
            throw new AssertionError("Loaded runtime identity differs from the reviewed native cohort");
        if (info.nativeImage() != "runtime".equals(System.getProperty("org.graalvm.nativeimage.imagecode")))
            throw new AssertionError("Native Image mode was frozen at build time");
    }

    /** Requires an attempted load to fail with the requested error category. */
    private static MxcException failure(ErrorCode expected) {
        try (Mxc unexpected = Mxc.create()) { throw new AssertionError("Expected " + expected + ", loaded " + unexpected.runtimeInfo()); }
        catch (MxcException exception) {
            if (exception.code() != expected) throw new AssertionError("Expected " + expected + ", got " + exception.code(), exception);
            if (expected == ErrorCode.NATIVE_ACCESS_DENIED && !exception.getMessage().contains("--enable-native-access="))
                throw new AssertionError("Denied native access needs an actionable mode-specific argument");
            return exception;
        }
    }
}
