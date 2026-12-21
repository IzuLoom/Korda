package lab.bootstrap;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Immutable SR-LAB run manifest ({@code run.json}) with strict schema validation,
 * atomic sealing, and full bidirectional repository hash verification.
 *
 * @param schema manifest schema version (must be 1)
 * @param runId unique run UUID string
 * @param korda 40-char lowercase Git commit SHA of Korda
 * @param upstream 40-char lowercase Git commit SHA of Microsoft ASP.NET Core reference
 * @param upstreamRoot absolute path to verified upstream checkout
 * @param version exact stable release or SHA-qualified version selected by the producer and readers
 * @param repository relative repository root (must be {@code repo})
 * @param files inventoried files under {@code repo/}
 * @param tools pinned tool version map
 * @param producer producer OS and architecture metadata
 * @param seed deterministic seed value
 * @param fixtures 64-char lowercase SHA-256 of tracked fixtures
 * @param locks 64-char lowercase SHA-256 of tracked locks and verification metadata
 */
public record RunManifest(
    int schema,
    String runId,
    String korda,
    String upstream,
    String upstreamRoot,
    String version,
    String repository,
    List<StagedFile> files,
    Tools tools,
    Producer producer,
    long seed,
    String fixtures,
    String locks
) {
    /** Required ASP.NET Core 11.0.1 reference commit SHA per SR-LAB. */
    public static final String EXPECTED_UPSTREAM_SHA = "eaa350d1b3433cb72cdc1c80529274914e73374e";

    private static final Pattern HEX_40 = Pattern.compile("^[0-9a-f]{40}$");
    private static final Pattern HEX_64 = Pattern.compile("^[0-9a-f]{64}$");
    private static final Set<String> TOP_KEYS = Set.of(
        "schema", "runId", "korda", "upstream", "upstreamRoot", "version",
        "repository", "files", "tools", "producer", "seed", "fixtures", "locks"
    );
    private static final Set<String> FILE_KEYS = Set.of("path", "bytes", "sha256");
    private static final Set<String> TOOL_KEYS = Set.of("gradle", "java", "dotnetSdk", "framework", "node");
    private static final Set<String> PRODUCER_KEYS = Set.of("os", "arch");

    /**
     * Validates all SR-LAB manifest invariants on construction.
     *
     * @param schema schema version
     * @param runId run UUID
     * @param korda Korda HEAD SHA
     * @param upstream upstream SHA
     * @param upstreamRoot absolute upstream path
     * @param version artifact version
     * @param repository relative repository path
     * @param files staged file inventory
     * @param tools pinned tool identities
     * @param producer producer host metadata
     * @param seed deterministic seed
     * @param fixtures fixtures digest
     * @param locks locks digest
     */
    public RunManifest {
        if (schema != 1) {
            throw new IllegalArgumentException("Manifest schema must be 1, got " + schema);
        }
        WorkRoots.parseId(runId);
        if (korda == null || !HEX_40.matcher(korda).matches()) {
            throw new IllegalArgumentException("Manifest korda must be 40-char lowercase hex: " + korda);
        }
        if (!EXPECTED_UPSTREAM_SHA.equals(upstream)) {
            throw new IllegalArgumentException(
                "Manifest upstream must equal " + EXPECTED_UPSTREAM_SHA + ", got " + upstream);
        }
        if (upstreamRoot == null || upstreamRoot.isBlank() || !Path.of(upstreamRoot).isAbsolute()) {
            throw new IllegalArgumentException("Manifest upstreamRoot must be an absolute path: " + upstreamRoot);
        }
        String expectedVersion = PublicationVersion.current().forCommit(korda);
        if (!expectedVersion.equals(version)) {
            throw new IllegalArgumentException(
                "Manifest version must equal '" + expectedVersion + "', got '" + version + "'");
        }
        if (!"repo".equals(repository)) {
            throw new IllegalArgumentException("Manifest repository must equal 'repo', got '" + repository + "'");
        }
        if (files == null || files.isEmpty()) {
            throw new IllegalArgumentException("Manifest files inventory must not be empty");
        }
        Set<String> seenPaths = new HashSet<>();
        for (StagedFile file : files) {
            if (file == null) {
                throw new IllegalArgumentException("Manifest file entry must not be null");
            }
            if (!seenPaths.add(file.path())) {
                throw new IllegalArgumentException("Duplicate staged file path in manifest: " + file.path());
            }
        }
        files = List.copyOf(files);
        if (tools == null) {
            throw new IllegalArgumentException("Manifest tools must not be null");
        }
        if (producer == null) {
            throw new IllegalArgumentException("Manifest producer must not be null");
        }
        if (fixtures == null || !HEX_64.matcher(fixtures).matches()) {
            throw new IllegalArgumentException("Manifest fixtures must be 64-char lowercase hex: " + fixtures);
        }
        if (locks == null || !HEX_64.matcher(locks).matches()) {
            throw new IllegalArgumentException("Manifest locks must be 64-char lowercase hex: " + locks);
        }
    }

    /**
     * Inventory record for one staged file under {@code repo/}.
     *
     * @param path manifest-relative POSIX path starting with {@code repo/}
     * @param bytes exact file size in bytes
     * @param sha256 64-char lowercase SHA-256 hex digest
     */
    public record StagedFile(String path, long bytes, String sha256) {
        /**
         * Validates path confinement under {@code repo/}, non-negative size, and lowercase SHA-256 format.
         *
         * @param path manifest-relative path
         * @param bytes byte count
         * @param sha256 lowercase SHA-256 digest
         */
        public StagedFile {
            if (path == null || !path.startsWith("repo/")) {
                throw new IllegalArgumentException("Staged file path must stay under repo/: " + path);
            }
            DigestSets.validateRelativePosixPath(path);
            if (bytes < 0) {
                throw new IllegalArgumentException("Staged file bytes must be >= 0: " + bytes);
            }
            if (sha256 == null || !HEX_64.matcher(sha256).matches()) {
                throw new IllegalArgumentException("Staged file sha256 must be 64-char lowercase hex: " + sha256);
            }
        }
    }

    /**
     * Pinned tool versions recorded in the manifest.
     *
     * @param gradle Gradle wrapper version
     * @param java producer JDK 27 vendor and full runtime version
     * @param dotnetSdk pinned .NET SDK version
     * @param framework pinned .NET runtime framework version
     * @param node pinned Node.js version
     */
    public record Tools(String gradle, String java, String dotnetSdk, String framework, String node) {
        /**
         * Requires the exact SR-B01 and SR-LAB tool versions. Readers separately compare the executing JVM.
         *
         * @param gradle Gradle version
         * @param java JDK identity string
         * @param dotnetSdk .NET SDK version
         * @param framework ASP.NET Core framework version
         * @param node Node version
         * @throws IllegalArgumentException if an identity is missing or differs from its pin
         */
        public Tools {
            requireNonBlank("tools.java", java);
            if (!"9.8.1".equals(gradle) || !"11.0.101".equals(dotnetSdk)
                    || !"11.0.1".equals(framework) || !"24.23.0".equals(node)) {
                throw new IllegalArgumentException("Manifest tools do not match the pinned Gradle, .NET and Node versions");
            }
        }
    }

    /**
     * Host operating system and architecture of the producer.
     *
     * @param os operating system name
     * @param arch CPU architecture name
     */
    public record Producer(String os, String arch) {
        /**
         * Validates non-blank producer host metadata.
         *
         * @param os operating system name
         * @param arch CPU architecture name
         */
        public Producer {
            requireNonBlank("producer.os", os);
            requireNonBlank("producer.arch", arch);
        }
    }

    /**
     * Parses a strict UTF-8 JSON string into a validated {@link RunManifest}.
     * Rejects duplicate keys, unknown fields, missing fields, and out-of-root paths.
     *
     * @param json UTF-8 JSON content
     * @return validated manifest instance
     */
    public static RunManifest parse(String json) {
        Map<String, Object> root = JsonStrict.parseObject(json);
        requireExactKeys("run.json", root, TOP_KEYS);

        int schema = Math.toIntExact(requireLong(root, "schema"));
        String runId = requireString(root, "runId");
        String korda = requireString(root, "korda");
        String upstream = requireString(root, "upstream");
        String upstreamRoot = requireString(root, "upstreamRoot");
        String version = requireString(root, "version");
        String repository = requireString(root, "repository");
        long seed = requireLong(root, "seed");
        String fixtures = requireString(root, "fixtures");
        String locks = requireString(root, "locks");

        List<Object> rawFiles = requireList(root, "files");
        List<StagedFile> files = new ArrayList<>(rawFiles.size());
        for (int i = 0; i < rawFiles.size(); i++) {
            Object elem = rawFiles.get(i);
            if (!(elem instanceof Map<?, ?> map)) {
                throw new IllegalArgumentException("files[" + i + "] must be a JSON object");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> fileObj = (Map<String, Object>) map;
            requireExactKeys("files[" + i + "]", fileObj, FILE_KEYS);
            files.add(new StagedFile(
                requireString(fileObj, "path"),
                requireLong(fileObj, "bytes"),
                requireString(fileObj, "sha256")
            ));
        }

        Map<String, Object> toolsObj = requireObject(root, "tools");
        requireExactKeys("tools", toolsObj, TOOL_KEYS);
        Tools tools = new Tools(
            requireString(toolsObj, "gradle"),
            requireString(toolsObj, "java"),
            requireString(toolsObj, "dotnetSdk"),
            requireString(toolsObj, "framework"),
            requireString(toolsObj, "node")
        );

        Map<String, Object> prodObj = requireObject(root, "producer");
        requireExactKeys("producer", prodObj, PRODUCER_KEYS);
        Producer producer = new Producer(
            requireString(prodObj, "os"),
            requireString(prodObj, "arch")
        );

        return new RunManifest(
            schema, runId, korda, upstream, upstreamRoot, version,
            repository, files, tools, producer, seed, fixtures, locks
        );
    }

    /**
     * Serializes this manifest into deterministic UTF-8 JSON.
     *
     * @return JSON text ending with a newline
     */
    public String toJson() {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("schema", schema);
        root.put("runId", runId);
        root.put("korda", korda);
        root.put("upstream", upstream);
        root.put("upstreamRoot", upstreamRoot);
        root.put("version", version);
        root.put("repository", repository);

        List<Map<String, Object>> fileList = new ArrayList<>(files.size());
        for (StagedFile f : files) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("path", f.path());
            entry.put("bytes", f.bytes());
            entry.put("sha256", f.sha256());
            fileList.add(entry);
        }
        root.put("files", fileList);

        Map<String, Object> toolsMap = new LinkedHashMap<>();
        toolsMap.put("gradle", tools.gradle());
        toolsMap.put("java", tools.java());
        toolsMap.put("dotnetSdk", tools.dotnetSdk());
        toolsMap.put("framework", tools.framework());
        toolsMap.put("node", tools.node());
        root.put("tools", toolsMap);

        Map<String, Object> prodMap = new LinkedHashMap<>();
        prodMap.put("os", producer.os());
        prodMap.put("arch", producer.arch());
        root.put("producer", prodMap);

        root.put("seed", seed);
        root.put("fixtures", fixtures);
        root.put("locks", locks);
        return JsonStrict.stringify(root) + "\n";
    }

    /**
     * Inventories every regular file under {@code <runDir>/repo}, rejecting symlinks and sorting paths by UTF-8 bytes.
     *
     * @param runDir exclusive run root directory containing {@code repo/}
     * @return sorted list of staged file inventory entries
     * @throws IOException if directory traversal or hashing fails
     */
    public static List<StagedFile> inventoryRepository(Path runDir) throws IOException {
        Path repoDir = runDir.resolve("repo");
        if (!Files.isDirectory(repoDir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("Missing staged repository directory: " + repoDir);
        }
        List<Path> discovered = new ArrayList<>();
        try (var walk = Files.walk(repoDir)) {
            walk.forEach(p -> {
                if (Files.isSymbolicLink(p)) {
                    throw new IllegalStateException("Symbolic link forbidden inside staged repo: " + p);
                }
                if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                    discovered.add(p);
                } else if (!Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IllegalStateException("Unexpected special file in staged repository: " + p);
                }
            });
        }
        List<StagedFile> result = new ArrayList<>(discovered.size());
        for (Path p : discovered) {
            String rel = "repo/" + repoDir.relativize(p).toString().replace(java.io.File.separatorChar, '/');
            long size = Files.size(p);
            String sha = DigestSets.sha256Hex(p);
            result.add(new StagedFile(rel, size, sha));
        }
        result.sort(Comparator.comparing(StagedFile::path));
        return result;
    }

    /**
     * Atomically writes and seals {@code run.json} via a sibling temporary file, fsync, and {@code ATOMIC_MOVE}.
     * Fails closed if {@code run.json} already exists.
     *
     * @param manifestPath target {@code run.json} path
     * @param manifest validated manifest to seal
     * @throws IOException if writing, syncing, or atomic rename fails
     */
    public static void writeAtomically(Path manifestPath, RunManifest manifest) throws IOException {
        if (Files.exists(manifestPath, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("Refusing to overwrite existing manifest: " + manifestPath);
        }
        WorkRoots.rejectSymlinkComponents(manifestPath);
        Path tmp = manifestPath.resolveSibling("run.json.tmp." + UUID.randomUUID());
        byte[] payload = manifest.toJson().getBytes(StandardCharsets.UTF_8);
        try {
            try (FileChannel ch = FileChannel.open(
                    tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                ByteBuffer buf = ByteBuffer.wrap(payload);
                while (buf.hasRemaining()) {
                    ch.write(buf);
                }
                ch.force(true);
            }
            Files.move(tmp, manifestPath, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException ex) {
            Files.deleteIfExists(tmp);
            throw ex;
        }
    }

    /**
     * Reads a sealed {@code run.json}, validates its schema, and bidirectionally verifies every file under {@code repo/}.
     * Fails on missing files, tampered bytes, unexpected extra files, or symbolic links.
     *
     * @param manifestPath path to {@code run.json}
     * @param kordaCheckoutRoot Korda checkout root for path confinement checks
     * @return verified manifest
     * @throws IOException if reading or hashing fails
     */
    public static RunManifest readAndVerify(Path manifestPath, Path kordaCheckoutRoot) throws IOException {
        Path verifiedPath = WorkRoots.requireExistingSealedManifest(manifestPath.toString(), kordaCheckoutRoot);
        String content = Files.readString(verifiedPath, StandardCharsets.UTF_8);
        RunManifest manifest = parse(content);
        verifyRepositoryIntegrity(verifiedPath.getParent(), manifest);
        return manifest;
    }

    /**
     * Bidirectionally verifies that every file recorded in the manifest matches on disk and no extra files exist.
     *
     * @param runDir parent directory of {@code run.json}
     * @param manifest parsed manifest
     * @throws IOException if file traversal or hashing fails
     */
    public static void verifyRepositoryIntegrity(Path runDir, RunManifest manifest) throws IOException {
        Path repoDir = runDir.resolve(manifest.repository());
        if (!Files.isDirectory(repoDir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("Missing repository directory: " + repoDir);
        }
        Map<String, StagedFile> expected = new HashMap<>();
        for (StagedFile file : manifest.files()) {
            expected.put(file.path(), file);
            Path target = resolveUnderRunDir(runDir, file.path());
            if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                    || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalStateException("Missing staged file declared in manifest: " + file.path());
            }
            long actualBytes = Files.size(target);
            if (actualBytes != file.bytes()) {
                throw new IllegalStateException(
                    "Staged file size mismatch for " + file.path()
                        + ": expected " + file.bytes() + ", got " + actualBytes);
            }
            String actualHash = DigestSets.sha256Hex(target);
            if (!file.sha256().equals(actualHash)) {
                throw new IllegalStateException(
                    "Staged file SHA-256 mismatch for " + file.path()
                        + ": expected " + file.sha256() + ", got " + actualHash);
            }
        }
        List<StagedFile> actualInventory = inventoryRepository(runDir);
        for (StagedFile actual : actualInventory) {
            if (!expected.containsKey(actual.path())) {
                throw new IllegalStateException("Unexpected uninventoried file in staged repo: " + actual.path());
            }
        }
    }

    /**
     * Resolves a manifest-relative path under {@code runDir}, rejecting symlinks and escapes.
     *
     * @param runDir run root directory
     * @param relPosix relative POSIX path
     * @return resolved path inside {@code runDir}
     */
    private static Path resolveUnderRunDir(Path runDir, String relPosix) {
        Path normalizedRoot = runDir.toAbsolutePath().normalize();
        Path cursor = normalizedRoot;
        for (String segment : relPosix.split("/")) {
            cursor = cursor.resolve(segment);
            if (Files.isSymbolicLink(cursor)) {
                throw new IllegalStateException("Symbolic link forbidden inside run root: " + relPosix);
            }
        }
        if (!cursor.normalize().startsWith(normalizedRoot)) {
            throw new IllegalStateException("Path escapes run root: " + relPosix);
        }
        return cursor;
    }

    /**
     * Ensures a JSON object contains strictly the expected key set without missing or unknown fields.
     *
     * @param label context name for error messages
     * @param map parsed JSON object
     * @param expected exact allowed key set
     */
    private static void requireExactKeys(String label, Map<String, Object> map, Set<String> expected) {
        for (String key : expected) {
            if (!map.containsKey(key)) {
                throw new IllegalArgumentException(label + ": missing required field '" + key + "'");
            }
        }
        for (String key : map.keySet()) {
            if (!expected.contains(key)) {
                throw new IllegalArgumentException(label + ": unknown field '" + key + "'");
            }
        }
    }

    /**
     * Extracts a required non-null string value from a JSON object.
     *
     * @param map parsed JSON object
     * @param key field name
     * @return string value
     */
    private static String requireString(Map<String, Object> map, String key) {
        Object val = map.get(key);
        if (!(val instanceof String s)) {
            throw new IllegalArgumentException("Expected string for field '" + key + "'");
        }
        return s;
    }

    /**
     * Extracts a required integral number value from a JSON object.
     *
     * @param map parsed JSON object
     * @param key field name
     * @return long value
     */
    private static long requireLong(Map<String, Object> map, String key) {
        Object val = map.get(key);
        if (!(val instanceof Long l)) {
            throw new IllegalArgumentException("Expected integer for field '" + key + "'");
        }
        return l;
    }

    /**
     * Extracts a required list value from a JSON object.
     *
     * @param map parsed JSON object
     * @param key field name
     * @return list value
     */
    @SuppressWarnings("unchecked")
    private static List<Object> requireList(Map<String, Object> map, String key) {
        Object val = map.get(key);
        if (!(val instanceof List<?> list)) {
            throw new IllegalArgumentException("Expected array for field '" + key + "'");
        }
        return (List<Object>) list;
    }

    /**
     * Extracts a required nested JSON object value from a JSON object.
     *
     * @param map parsed JSON object
     * @param key field name
     * @return object map
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> requireObject(Map<String, Object> map, String key) {
        Object val = map.get(key);
        if (!(val instanceof Map<?, ?> obj)) {
            throw new IllegalArgumentException("Expected object for field '" + key + "'");
        }
        return (Map<String, Object>) obj;
    }

    /**
     * Ensures a string field is non-null and non-blank.
     *
     * @param label field label
     * @param value string value
     */
    private static void requireNonBlank(String label, String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(label + " must not be blank");
        }
    }
}
