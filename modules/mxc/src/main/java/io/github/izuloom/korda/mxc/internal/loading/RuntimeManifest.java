package io.github.izuloom.korda.mxc.internal.loading;

import io.github.izuloom.korda.mxc.ErrorCode;
import io.github.izuloom.korda.mxc.MxcException;
import io.github.izuloom.korda.mxc.config.JsonValue;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Strict parsing follows, and never establishes, the compiled manifest trust check. */
final class RuntimeManifest {
    /** Maximum size of the native runtime manifest accepted by the loader. */
    static final int MAX_BYTES = 65536;
    /** Portable character and prefix rules for an individual bundle path component. */
    private static final Pattern SEGMENT = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");
    /** Linux runtime prerequisite identifiers accepted by the manifest parser. */
    private static final Set<String> PROBES = Set.of("runtime.glibc", "runtime.openssl", "runtime.elf",
            "bubblewrap.executable", "bubblewrap.userns", "bubblewrap.netns", "bubblewrap.seccomp",
            "bubblewrap.network_helpers", "lxc.executable", "lxc.unprivileged", "lxc.privileged");

    /** Describes a manifest member's relative path, role, expected digest and execute permission. */
    record Entry(String path, String role, String sha256, boolean executable) {}

    private final RuntimeTarget target;
    private final String digest;
    private final String minimumVersion;
    private final byte[] bytes;
    private final List<Entry> files;

    /**
     * Retains an immutable snapshot of validated manifest metadata, including a defensive copy of the raw
     * bytes.
     */
    private RuntimeManifest(RuntimeTarget target, String digest, String minimumVersion, byte[] bytes,
            List<Entry> files) {
        this.target = target;
        this.digest = digest;
        this.minimumVersion = minimumVersion;
        this.bytes = bytes.clone();
        this.files = List.copyOf(files);
    }

    /**
     * Authenticates and decodes the runtime manifest for the selected target and compiled release cohort.
     */
    static RuntimeManifest parse(byte[] bytes, RuntimeTarget target) {
        LoadFailure.require(bytes.length <= MAX_BYTES, "Runtime manifest exceeds 64 KiB");
        String expected = RuntimeExpectations.MANIFEST_SHA256.get(target.id);
        String digest = RuntimeLocator.digest(bytes);
        LoadFailure.require(expected != null && expected.equals(digest), "Runtime manifest differs from compiled SDK trust");
        try {
            String json = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
            Map<String, JsonValue> object = object(JsonValue.parse(json));
            keys(object, "schemaVersion sdkVersion nativeVersion upstreamCommit runtimeId targetTriple libc abiManifestSha256 nativeFeatures files systemDependencies licenses");
            JsonValue version = object.get("schemaVersion");
            LoadFailure.require(version instanceof JsonValue.NumberValue n && n.value().scale() <= 0
                    && n.value().compareTo(java.math.BigDecimal.ONE) == 0, "Unsupported manifest format");
            equal(object, "sdkVersion", RuntimeExpectations.SDK_VERSION);
            safeSegment(RuntimeExpectations.SDK_VERSION);
            equal(object, "nativeVersion", RuntimeExpectations.NATIVE_VERSION);
            equal(object, "upstreamCommit", RuntimeExpectations.UPSTREAM_COMMIT);
            equal(object, "abiManifestSha256", RuntimeExpectations.ABI_SHA256);
            equal(object, "runtimeId", target.id);
            equal(object, "targetTriple", target.triple);
            Map<String, JsonValue> libc = object(object.get("libc"));
            keys(libc, "family minimumVersion");
            equal(libc, "family", switch (target) {
                case LINUX_X86 -> "glibc";
                case MACOS_ARM -> "libSystem";
                case WINDOWS_X86 -> "win32";
            });
            String minimumVersion = string(libc, "minimumVersion", 32);
            LoadFailure.require(minimumVersion.matches(target == RuntimeTarget.LINUX_X86
                    ? "2\\.[0-9]+(?:\\.[0-9]+)?" : "[0-9]+\\.[0-9]+(?:\\.[0-9]+)?"),
                    "Invalid native deployment minimum");
            LoadFailure.require(array(object.get("nativeFeatures")).isEmpty(), "Unexpected native features");
            List<Entry> files = new ArrayList<>();
            Set<String> paths = new HashSet<>();
            int libraries = 0;
            for (JsonValue value : array(object.get("files"))) {
                Map<String, JsonValue> file = object(value);
                keys(file, "path role sha256 executable");
                String path = relative(string(file, "path", 512));
                LoadFailure.require(paths.add(path) && !path.equals("runtime.json"), "Duplicate/reserved native file path");
                String role = string(file, "role", 32);
                LoadFailure.require(Set.of("shared-library", "notice").contains(role), "Unexpected runtime file role or helper");
                LoadFailure.require(file.get("executable") instanceof JsonValue.BooleanValue b && !b.value(),
                        "Shared library and notice files must not have execute permission");
                String hash = string(file, "sha256", 64);
                LoadFailure.require(hash.matches("[0-9a-f]{64}"), "Invalid native file digest");
                if (role.equals("shared-library")) {
                    libraries++;
                    LoadFailure.require(path.equals(target.library), "Unexpected native library path");
                }
                files.add(new Entry(path, role, hash, false));
            }
            LoadFailure.require(libraries == 1, "The manifest must contain exactly one MXC shared library");
            Set<JsonValue> unique = new HashSet<>();
            for (JsonValue value : array(object.get("systemDependencies"))) {
                LoadFailure.require(unique.add(value), "Duplicate system dependency");
                Map<String, JsonValue> dependency = object(value);
                keys(dependency, "backend component requirement probe");
                Set<String> backends = target == RuntimeTarget.LINUX_X86
                        ? Set.of("runtime", "bubblewrap", "lxc") : Set.of("runtime");
                LoadFailure.require(backends.contains(string(dependency, "backend", 32)), "Unknown dependency backend");
                string(dependency, "component", 256);
                string(dependency, "requirement", 1024);
                Set<String> probes = switch (target) {
                    case LINUX_X86 -> PROBES;
                    case MACOS_ARM -> Set.of("runtime.dyld");
                    case WINDOWS_X86 -> Set.of("runtime.pe");
                };
                LoadFailure.require(probes.contains(string(dependency, "probe", 64)), "Unknown runtime dependency probe");
            }
            unique.clear();
            List<JsonValue> licenses = array(object.get("licenses"));
            LoadFailure.require(!licenses.isEmpty(), "Runtime license inventory is empty");
            for (JsonValue value : licenses) {
                LoadFailure.require(unique.add(value), "Duplicate runtime license");
                Map<String, JsonValue> license = object(value);
                keys(license, "component version licenseExpression noticePath sourceUrl");
                string(license, "component", 256);
                string(license, "version", 256);
                string(license, "licenseExpression", 256);
                String notice = relative(string(license, "noticePath", 512));
                LoadFailure.require(files.stream().anyMatch(e -> e.role().equals("notice") && e.path().equals(notice)),
                        "License refers to a missing notice");
                String source = string(license, "sourceUrl", 2048);
                java.net.URI uri = java.net.URI.create(source);
                LoadFailure.require("https".equals(uri.getScheme()) && uri.getHost() != null, "Invalid license source URL");
            }
            return new RuntimeManifest(target, digest, minimumVersion, bytes, files);
        } catch (MxcException error) {
            throw error;
        } catch (CharacterCodingException | IllegalArgumentException error) {
            throw LoadFailure.fail(ErrorCode.RUNTIME_MISMATCH, "Invalid runtime manifest", error);
        }
    }

    /** Reads a manifest object or reports a runtime mismatch for any other JSON type. */
    private static Map<String, JsonValue> object(JsonValue value) {
        if (value instanceof JsonValue.ObjectValue object) return object.values();
        throw LoadFailure.fail(ErrorCode.RUNTIME_MISMATCH, "Expected a manifest object");
    }

    /** Reads a manifest array or reports a runtime mismatch for any other JSON type. */
    private static List<JsonValue> array(JsonValue value) {
        if (value instanceof JsonValue.ArrayValue array) return array.values();
        throw LoadFailure.fail(ErrorCode.RUNTIME_MISMATCH, "Expected a manifest array");
    }

    /** Requires the manifest object to contain exactly the named properties. */
    private static void keys(Map<String, JsonValue> object, String expected) {
        LoadFailure.require(object.keySet().equals(Set.of(expected.split(" "))), "Unexpected runtime manifest fields");
    }

    /** Reads a nonempty bounded manifest string without NUL characters. */
    private static String string(Map<String, JsonValue> object, String name, int maximum) {
        if (object.get(name) instanceof JsonValue.StringValue string && !string.value().isEmpty()
                && string.value().length() <= maximum && string.value().indexOf('\0') < 0) return string.value();
        throw LoadFailure.fail(ErrorCode.RUNTIME_MISMATCH, "Invalid runtime manifest string: " + name);
    }

    /** Requires a runtime cohort string to match the compiled expectation. */
    private static void equal(Map<String, JsonValue> object, String name, String expected) {
        LoadFailure.require(string(object, name, 256).equals(expected), "Runtime cohort mismatch: " + name);
    }

    /** Accepts a single portable path component and rejects traversal segments. */
    static String safeSegment(String segment) {
        LoadFailure.require(SEGMENT.matcher(segment).matches() && !segment.equals(".") && !segment.equals(".."),
                "Unsafe runtime path component");
        return segment;
    }

    /** Validates each component of a bundle relative path. */
    static String relative(String value) {
        for (String segment : value.split("/", -1)) safeSegment(segment);
        return value;
    }

    /** Returns the runtime target authenticated by this manifest. */
    RuntimeTarget target() { return target; }
    /** Returns the lowercase SHA-256 digest of the authenticated manifest bytes. */
    String digest() { return digest; }
    /** Returns the minimum host version required by this runtime. */
    String minimumVersion() { return minimumVersion; }
    /** Returns a defensive copy of the authenticated manifest bytes. */
    byte[] bytes() { return bytes.clone(); }
    /** Returns the immutable inventory of files named in the manifest. */
    List<Entry> files() { return files; }
}
