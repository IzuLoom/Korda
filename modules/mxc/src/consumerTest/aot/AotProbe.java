package acceptance.aot;

import consumer.RuntimeSmoke;
import io.github.izuloom.korda.mxc.Mxc;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;

/** Runtime-selected paths deliberately prevent constant-resource inference. */
public final class AotProbe {
    /** Prevents construction of the standalone Native Image probe. */
    private AotProbe() {}
    /** Verifies the packaged resources and foreign linkage of the selected Native Image launch mode. */
    public static void main(String[] arguments) throws Exception {
        if (arguments.length != 2)
            throw new IllegalArgumentException("Mode and resource hash file required");
        var hashes = Files.readAllLines(Path.of(arguments[1]));
        if (hashes.isEmpty() || hashes.size() % 2 != 0)
            throw new IllegalArgumentException("Resource hash file needs alternating paths and hashes");
        for (int index = 0; index < hashes.size(); index += 2) {
            String path = hashes.get(index);
            // Resolve through the defining SDK module/class, including JPMS images.
            try (InputStream input = Mxc.class.getResourceAsStream("/" + path)) {
                if (input == null) throw new IllegalStateException("MISSING_DYNAMIC_SDK_RESOURCE " + path);
                MessageDigest hash = MessageDigest.getInstance("SHA-256");
                byte[] buffer = new byte[65536];
                for (int count; (count = input.read(buffer)) != -1;) hash.update(buffer, 0, count);
                if (!HexFormat.of().formatHex(hash.digest()).equals(hashes.get(index + 1)))
                    throw new AssertionError("Embedded resource bytes differ from the candidate JAR: " + path);
            }
        }
        if (arguments[0].equals("load")) {
            try (Mxc client = Mxc.create()) {
                if (!client.runtimeInfo().nativeImage()
                        || !client.runtimeInfo().nativeVersion().matches("\\d+\\.\\d+\\.\\d+"))
                    throw new AssertionError("Genuine native SDK did not initialize at image runtime");
                client.availableBackends();
                client.platformSupport();
                client.telemetry().consentStatus();
                RuntimeSmoke.checkWindowsConsent(client);
                RuntimeSmoke.checkHostProcess(client);
                System.out.println("REAL_SDK " + client.runtimeInfo().runtimeId() + " " + client.runtimeInfo().libraryPath());
            }
        } else if (!arguments[0].equals("resources")) throw new IllegalArgumentException("Unknown mode");
        System.out.println("DYNAMIC_RESOURCE_HASHES_PASSED " + (hashes.size() / 2));
    }
}
