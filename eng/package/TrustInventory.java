import java.lang.reflect.Field;
import java.util.Map;

/** Inspect compiled immutable trust in a test JVM; no native entry is made. */
public final class TrustInventory {
    private TrustInventory() {}
    public static void main(String[] arguments) throws Exception {
        Class<?> type = Class.forName("io.github.izuloom.korda.mxc.internal.loading.RuntimeExpectations");
        for (String name : new String[]{"SDK_VERSION", "NATIVE_VERSION", "UPSTREAM_COMMIT", "ABI_SHA256", "SCHEMA_SHA256"})
            System.out.println(name + "=" + field(type, name));
        Object raw = field(type, "MANIFEST_SHA256");
        if (!(raw instanceof Map<?, ?> values) || values.size() != 2) throw new AssertionError("Invalid compiled runtime trust set");
        for (var entry : values.entrySet()) System.out.println(entry.getKey() + "=" + entry.getValue());
    }
    private static Object field(Class<?> type, String name) throws Exception {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(null);
    }
}
