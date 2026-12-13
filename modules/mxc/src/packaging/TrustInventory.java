import java.lang.reflect.Field;
import java.util.Map;

/** Inspects the trust anchors compiled into the SDK without invoking the native runtime. */
public final class TrustInventory {
    /** Prevents instantiation of the command-line probe. */
    private TrustInventory() {}
    /** Prints each identity and runtime fingerprint as a key-value pair for package verification. */
    public static void main(String[] arguments) throws Exception {
        Class<?> type = Class.forName("io.github.izuloom.korda.mxc.internal.loading.RuntimeExpectations");
        for (String name : new String[]{"SDK_VERSION", "NATIVE_VERSION", "UPSTREAM_COMMIT", "ABI_SHA256", "SCHEMA_SHA256"})
            System.out.println(name + "=" + field(type, name));
        Object raw = field(type, "MANIFEST_SHA256");
        if (!(raw instanceof Map<?, ?> values) || values.isEmpty()) throw new AssertionError("Invalid compiled runtime trust set");
        for (var entry : values.entrySet()) System.out.println(entry.getKey() + "=" + entry.getValue());
    }
    /** Reads a named constant from the package-private runtime inventory. */
    private static Object field(Class<?> type, String name) throws Exception {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(null);
    }
}
