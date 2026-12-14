package io.github.izuloom.korda.mxc.internal.loading;

import io.github.izuloom.korda.mxc.ErrorCode;
import java.io.IOException;
import java.io.InputStream;
import java.net.JarURLConnection;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.FileLockInterruptionException;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/**
 * Verifies a packaged or external native runtime and materializes the packaged runtime in a private cache.
 */
final class RuntimeLocator {
    /** Opens and inspects runtime files without dereferencing symbolic links. */
    private static final LinkOption NOFOLLOW = LinkOption.NOFOLLOW_LINKS;
    /** Classpath resource directory containing the packaged runtime bundles. */
    private static final String PREFIX = "META-INF/korda-mxc/";

    /** Prevents construction of the runtime resource utility. */
    private RuntimeLocator() {}

    /** Reads the matching packaged manifest and rejects conflicting copies from the defining loader. */
    static RuntimeManifest embedded(RuntimeTarget target) throws IOException {
        String path = PREFIX + target.id + "/runtime.json";
        byte[] own;
        try (InputStream input = resource(path)) {
            own = limited(input, RuntimeManifest.MAX_BYTES);
        }
        RuntimeManifest manifest = RuntimeManifest.parse(own, target);
        ClassLoader definition = NativeLibrary.class.getClassLoader();
        if (definition != null) {
            Enumeration<URL> resources = definition.getResources(path);
            while (resources.hasMoreElements()) {
                try (InputStream input = openLocalResource(resources.nextElement())) {
                    byte[] duplicate = limited(input, RuntimeManifest.MAX_BYTES);
                    LoadFailure.require(Arrays.equals(own, duplicate), "Conflicting runtime resource definitions");
                    RuntimeManifest.parse(duplicate, target);
                }
            }
        }
        for (RuntimeManifest.Entry entry : manifest.files()) {
            String resourcePath = PREFIX + target.id + "/" + entry.path();
            try (InputStream input = resource(resourcePath)) {
                LoadFailure.require(digest(input).equals(entry.sha256()), "Bundled native resource checksum mismatch");
            }
            verifyResourceDuplicates(resourcePath, entry.sha256());
        }
        return manifest;
    }

    /** Reads a trusted external manifest after validating its normalized absolute path and ancestors. */
    static RuntimeManifest externalManifest(Path root, RuntimeTarget target, RuntimeFileTrust trust) throws IOException {
        LoadFailure.require(root.isAbsolute() && root.equals(root.normalize()), "External runtime directory must be absolute and normalized");
        checkAncestors(root, trust);
        Path path = root.resolve("runtime.json");
        trust.checkFile(path, false, true, 0400);
        try (InputStream input = Files.newInputStream(path, NOFOLLOW)) {
            return RuntimeManifest.parse(limited(input, RuntimeManifest.MAX_BYTES), target);
        }
    }

    /**
     * Populates or reuses the digest keyed private cache and verifies the resulting bundle before
     * returning it.
     */
    static Path cache(RuntimeManifest manifest, RuntimeFileTrust trust) throws IOException {
        Path base = cacheBase(manifest.target());
        createBase(base, trust);
        Path current = base;
        for (String part : List.of("izuloom", "korda-mxc", "v1", RuntimeExpectations.SDK_VERSION, manifest.target().id)) {
            current = current.resolve(RuntimeManifest.safeSegment(part));
            privateDirectory(current, trust);
        }
        Path target = current.resolve(manifest.digest());
        Path lockPath = current.resolve(manifest.digest() + ".lock");
        try (FileChannel channel = FileChannel.open(lockPath,
                Set.of(StandardOpenOption.CREATE, StandardOpenOption.WRITE, NOFOLLOW),
                trust.attributes(0600))) {
            trust.checkFile(lockPath, false, false, 0600);
            try (var _ = lockEntry(channel, manifest.target())) {
                if (Files.exists(target, NOFOLLOW)) {
                    verify(target, manifest, trust, false);
                    return target;
                }
                Path staging = Files.createTempDirectory(current, ".extract-", trust.attributes(0700));
                try {
                    boolean darwin = manifest.target() == RuntimeTarget.MACOS_ARM;
                    Path manifestFile = staging.resolve("runtime.json");
                    if (!darwin) writeNew(manifestFile, manifest.bytes(), trust);
                    for (RuntimeManifest.Entry entry : manifest.files()) {
                        Path output = staging.resolve(entry.path());
                        Path directory = staging;
                        Path relativeParent = staging.relativize(output.getParent());
                        for (Path component : relativeParent) {
                            directory = directory.resolve(component);
                            privateDirectory(directory, trust);
                        }
                        String resource = PREFIX + manifest.target().id + "/" + entry.path();
                        // On Darwin, force(true) requests a device-wide flush. Write each notice
                        // synchronously and issue the final full flush on the completed manifest.
                        boolean syncNotice = darwin && entry.role().equals("notice");
                        try (InputStream input = resource(resource);
                             FileChannel file = FileChannel.open(output, syncNotice
                                     ? Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, NOFOLLOW, StandardOpenOption.SYNC)
                                     : Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, NOFOLLOW),
                                     trust.attributes(0600))) {
                            MessageDigest hash = newDigest();
                            byte[] buffer = new byte[65536];
                            int count;
                            while ((count = input.read(buffer)) != -1) {
                                hash.update(buffer, 0, count);
                                ByteBuffer block = ByteBuffer.wrap(buffer, 0, count);
                                while (block.hasRemaining()) file.write(block);
                            }
                            if (!syncNotice) file.force(true);
                            LoadFailure.require(HexFormat.of().formatHex(hash.digest()).equals(entry.sha256()), "Bundled native file checksum mismatch");
                        }
                        trust.sealFile(output, entry.executable());
                        verifyResourceDuplicates(resource, entry.sha256());
                    }
                    if (darwin) writeNew(manifestFile, manifest.bytes(), trust);
                    verify(staging, manifest, trust, false);
                    // No non-atomic fallback: an incomplete directory must never be published.
                    Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE);
                    verify(target, manifest, trust, false);
                    return target;
                } finally {
                    if (Files.exists(staging, NOFOLLOW)) removeStaging(staging);
                }
            }
        }
    }

    /**
     * Acquires the cache entry lock, waiting interruptibly for contenders on the same or another process.
     */
    private static FileLock lockEntry(FileChannel channel, RuntimeTarget target) throws IOException {
        for (;;) {
            if (Thread.currentThread().isInterrupted()) throw new FileLockInterruptionException();
            try {
                if (target != RuntimeTarget.WINDOWS_X86) return channel.lock();
                // Windows' blocking file lock can also block Thread.interrupt().
                FileLock acquired = channel.tryLock();
                if (acquired != null) return acquired;
            } catch (OverlappingFileLockException busy) {
                // Another defining SDK class loader in this VM holds or awaits this lock.
                // FileChannel.lock blocks across processes but throws for this case.
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new FileLockInterruptionException();
            }
        }
    }

    /** Verifies bundle file names, file types, permissions and digests against the selected manifest. */
    static void verify(Path root, RuntimeManifest manifest, RuntimeFileTrust trust, boolean external) throws IOException {
        if (external) checkAncestors(root, trust);
        Set<String> expected = new HashSet<>();
        expected.add("runtime.json");
        for (RuntimeManifest.Entry entry : manifest.files()) expected.add(entry.path());
        Set<String> actual = new HashSet<>();
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            /** Checks trust before descending into the next native bundle directory. */
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) throws IOException {
                trust.checkFile(directory, true, external, 0700);
                return FileVisitResult.CONTINUE;
            }

            /** Requires a regular file and records its portable bundle relative path. */
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                LoadFailure.require(!attributes.isSymbolicLink(), "Symlink in runtime bundle");
                LoadFailure.require(attributes.isRegularFile(), "Special file in runtime bundle");
                actual.add(root.relativize(file).toString().replace(java.io.File.separatorChar, '/'));
                return FileVisitResult.CONTINUE;
            }
        });
        LoadFailure.require(actual.equals(expected), "Runtime bundle inventory differs from the trusted manifest");
        Path runtimeJson = root.resolve("runtime.json");
        trust.checkFile(runtimeJson, false, external, 0400);
        try (InputStream input = Files.newInputStream(runtimeJson, NOFOLLOW)) {
            LoadFailure.require(Arrays.equals(limited(input, RuntimeManifest.MAX_BYTES), manifest.bytes()), "Runtime manifest changed after verification");
        }
        for (RuntimeManifest.Entry entry : manifest.files()) {
            Path file = root.resolve(entry.path());
            trust.checkFile(file, false, external, entry.executable() ? 0500 : 0400);
            try (InputStream input = Files.newInputStream(file, NOFOLLOW)) {
                LoadFailure.require(digest(input).equals(entry.sha256()), "Extracted native file checksum mismatch");
            }
            if (entry.role().equals("shared-library")) verifyLibrary(file, manifest.target());
        }
    }

    /** Requires every visible copy of a runtime resource to match the expected digest. */
    private static void verifyResourceDuplicates(String path, String expected) throws IOException {
        ClassLoader definition = NativeLibrary.class.getClassLoader();
        if (definition == null) return;
        Enumeration<URL> resources = definition.getResources(path);
        while (resources.hasMoreElements()) {
            try (InputStream input = openLocalResource(resources.nextElement())) {
                LoadFailure.require(digest(input).equals(expected), "Conflicting native resource bytes");
            }
        }
    }

    /** Checks the native library format and machine against the selected target. */
    private static void verifyLibrary(Path library, RuntimeTarget target) throws IOException {
        byte[] head;
        try (InputStream input = Files.newInputStream(library, NOFOLLOW)) {
            head = input.readNBytes(64);
            if (target == RuntimeTarget.WINDOWS_X86) {
                verifyPe(head, input);
                return;
            }
        }
        if (target == RuntimeTarget.MACOS_ARM) {
            ByteBuffer header = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN);
            // mach_header_64: magic, cputype, cpusubtype, filetype (MH_DYLIB).
            LoadFailure.require(head.length >= 32 && header.getInt(0) == 0xfeedfacf
                    && header.getInt(4) == 0x0100000c && header.getInt(12) == 6,
                    "Native library is not an arm64 Mach-O dylib");
            return;
        }
        LoadFailure.require(head.length == 64 && head[0] == 127 && head[1] == 'E' && head[2] == 'L'
                && head[3] == 'F' && head[4] == 2 && head[5] == 1 && head[6] == 1
                && head[16] == 3 && head[17] == 0 && head[18] == 62 && head[19] == 0,
                "Native library is not the expected little-endian ELF64 shared object");
    }

    /** Validates the header offset, signature and target machine of the Windows DLL. */
    private static void verifyPe(byte[] dosHeader, InputStream input) throws IOException {
        LoadFailure.require(dosHeader.length == 64 && dosHeader[0] == 'M' && dosHeader[1] == 'Z',
                "Native library does not have a PE DOS header");
        int offset = ByteBuffer.wrap(dosHeader).order(ByteOrder.LITTLE_ENDIAN).getInt(60);
        LoadFailure.require(offset >= dosHeader.length && offset < 1024 * 1024, "Invalid PE header offset");
        input.skipNBytes(offset - dosHeader.length);
        byte[] bytes = input.readNBytes(26);
        ByteBuffer pe = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        LoadFailure.require(bytes.length == 26 && pe.getInt(0) == 0x00004550 && pe.getShort(4) == (short) 0x8664
                && (pe.getShort(22) & 0x2002) == 0x2002 && pe.getShort(24) == 0x020b,
                "Native library is not an x64 PE32+ DLL");
    }

    /** Chooses an absolute native cache base from the environment or user home. */
    private static Path cacheBase(RuntimeTarget target) {
        String configured = System.getenv("XDG_CACHE_HOME");
        if (configured != null && !configured.isEmpty()) {
            Path path = Path.of(configured);
            if (path.isAbsolute()) return path.normalize();
        }
        boolean windows = target == RuntimeTarget.WINDOWS_X86;
        if (windows) {
            String localAppData = System.getenv("LOCALAPPDATA");
            if (localAppData != null && !localAppData.isEmpty() && Path.of(localAppData).isAbsolute())
                return Path.of(localAppData).normalize();
        }
        String home = System.getProperty("user.home");
        if (home == null || home.isEmpty() || !Path.of(home).isAbsolute())
            throw LoadFailure.fail(ErrorCode.IO_ERROR, "An absolute XDG_CACHE_HOME or user.home is required for the private native cache");
        return Path.of(home).normalize().resolve(windows ? "AppData/Local" : ".cache");
    }

    /** Creates missing cache ancestors and validates each directory before proceeding. */
    private static void createBase(Path path, RuntimeFileTrust trust) throws IOException {
        Path current = path.getRoot();
        if (trust instanceof WindowsFileSecurity) trust.checkAncestor(current, false);
        for (Path segment : path) {
            current = current.resolve(segment);
            if (!Files.exists(current, NOFOLLOW)) {
                try { Files.createDirectory(current, trust.attributes(0700)); }
                catch (FileAlreadyExistsException ignored) { /* Another process must still pass the checks below. */ }
            }
            trust.checkAncestor(current, false);
        }
    }

    /** Creates a private directory if missing and validates its trust attributes. */
    private static void privateDirectory(Path path, RuntimeFileTrust trust) throws IOException {
        try { Files.createDirectory(path, trust.attributes(0700)); }
        catch (FileAlreadyExistsException ignored) { /* Existing directories are verified, never silently chmodded. */ }
        trust.checkFile(path, true, false, 0700);
    }

    /** Checks all ancestors from the filesystem root to a normalized external runtime path. */
    private static void checkAncestors(Path path, RuntimeFileTrust trust) throws IOException {
        Path current = path.getRoot();
        trust.checkAncestor(current, true);
        for (Path segment : path) {
            current = current.resolve(segment);
            trust.checkAncestor(current, true);
        }
    }

    /** Writes a new private file, flushes its bytes and seals it against writes. */
    private static void writeNew(Path path, byte[] data, RuntimeFileTrust trust) throws IOException {
        try (FileChannel file = FileChannel.open(path, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, NOFOLLOW),
                trust.attributes(0600))) {
            ByteBuffer bytes = ByteBuffer.wrap(data);
            while (bytes.hasRemaining()) file.write(bytes);
            file.force(true);
        }
        trust.sealFile(path, false);
        trust.checkFile(path, false, false, 0400);
    }

    /** Deletes a staging tree from its leaves up. */
    private static void removeStaging(Path staging) throws IOException {
        try (var paths = Files.walk(staging)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(path);
        }
    }

    /** Opens a resource from the SDK's defining module, native image or local code source. */
    private static InputStream resource(String path) throws IOException {
        Class<?> definition = NativeLibrary.class;
        URL location = definition.getResource("/" + path);
        if (location != null) {
            // Named modules resolve their own resource. Native Image resolves
            // the reviewed embedded resources with its resource: URL protocol.
            if (definition.getModule().isNamed() || location.getProtocol().equals("resource"))
                return openLocalResource(location);
            var source = definition.getProtectionDomain().getCodeSource();
            if (source != null && source.getLocation() != null && source.getLocation().getProtocol().equals("file")) {
                try {
                    Path definingPath = Path.of(source.getLocation().toURI());
                    Enumeration<URL> matches = definition.getClassLoader().getResources(path);
                    while (matches.hasMoreElements()) {
                        URL candidate = matches.nextElement();
                        if (candidate.getProtocol().equals("file")
                                && Path.of(candidate.toURI()).equals(definingPath.resolve(path)))
                            return openLocalResource(candidate);
                        if (candidate.getProtocol().equals("jar") && candidate.openConnection() instanceof JarURLConnection jar
                                && jar.getJarFileURL().getProtocol().equals("file")
                                && Path.of(jar.getJarFileURL().toURI()).equals(definingPath))
                            return openLocalResource(candidate);
                    }
                } catch (URISyntaxException error) {
                    throw new IOException("Invalid SDK resource location", error);
                }
            }
        }
        throw LoadFailure.fail(ErrorCode.RUNTIME_NOT_FOUND, "Missing embedded MXC runtime resource in the defining SDK: " + path);
    }

    /** Opens a local file, resource or locally backed JAR entry and rejects remote URLs. */
    private static InputStream openLocalResource(URL url) throws IOException {
        if (url.getProtocol().equals("file") || url.getProtocol().equals("resource")) return url.openStream();
        if (url.getProtocol().equals("jar") && url.openConnection() instanceof JarURLConnection jar
                && jar.getJarFileURL().getProtocol().equals("file")) return jar.getInputStream();
        throw LoadFailure.fail(ErrorCode.RUNTIME_MISMATCH, "The MXC runtime must be a local SDK resource");
    }

    /** Reads the whole resource while enforcing its maximum byte length. */
    private static byte[] limited(InputStream input, int limit) throws IOException {
        byte[] bytes = input.readNBytes(limit + 1);
        LoadFailure.require(bytes.length <= limit, "Runtime resource exceeds its size limit");
        return bytes;
    }

    /** Returns the lowercase SHA-256 digest of the supplied bytes. */
    static String digest(byte[] bytes) { return HexFormat.of().formatHex(newDigest().digest(bytes)); }

    /** Streams an input through SHA-256 without taking ownership of the stream. */
    private static String digest(InputStream input) throws IOException {
        MessageDigest hash = newDigest();
        byte[] buffer = new byte[65536];
        int count;
        while ((count = input.read(buffer)) != -1) hash.update(buffer, 0, count);
        return HexFormat.of().formatHex(hash.digest());
    }

    /** Creates a SHA-256 digest instance for resource verification. */
    private static MessageDigest newDigest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
}
