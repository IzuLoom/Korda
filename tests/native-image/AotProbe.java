package acceptance.aot;

import consumer.RuntimeSmoke;
import io.github.izuloom.korda.mxc.Mxc;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.HexFormat;

/** Runtime-selected paths deliberately prevent constant-resource inference. */
public final class AotProbe {
    private AotProbe() {}
    public static void main(String[] arguments) throws Exception {
        if (arguments.length < 3 || arguments.length % 2 != 1)
            throw new IllegalArgumentException("mode followed by dynamic resource/hash pairs required");
        for (int index = 1; index < arguments.length; index += 2) {
            String path = arguments[index];
            // Resolve through the defining SDK module/class, including JPMS images.
            try (InputStream input = Mxc.class.getResourceAsStream("/" + path)) {
                if (input == null) throw new IllegalStateException("MISSING_DYNAMIC_SDK_RESOURCE " + path);
                MessageDigest hash = MessageDigest.getInstance("SHA-256");
                byte[] buffer = new byte[65536];
                for (int count; (count = input.read(buffer)) != -1;) hash.update(buffer, 0, count);
                if (!HexFormat.of().formatHex(hash.digest()).equals(arguments[index + 1]))
                    throw new AssertionError("Embedded resource bytes differ from the candidate JAR: " + path);
            }
        }
        if (arguments[0].equals("load")) {
            try (Mxc client = Mxc.create()) {
                if (!client.runtimeInfo().nativeImage() || !client.runtimeInfo().nativeVersion().equals("1.1.0"))
                    throw new AssertionError("Genuine native SDK did not initialize at image runtime");
                client.availableBackends();
                client.platformSupport();
                RuntimeSmoke.checkHostProcess(client);
                System.out.println("REAL_SDK " + client.runtimeInfo().runtimeId() + " " + client.runtimeInfo().libraryPath());
            }
        } else if (!arguments[0].equals("resources")) throw new IllegalArgumentException("Unknown mode");
        System.out.println("DYNAMIC_RESOURCE_HASHES_PASSED " + (arguments.length / 2));
    }
}
