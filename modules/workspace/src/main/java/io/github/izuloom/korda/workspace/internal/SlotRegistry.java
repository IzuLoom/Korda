package io.github.izuloom.korda.workspace.internal;

import io.github.izuloom.korda.workspace.HostGuard;
import io.github.izuloom.korda.workspace.TargetRef;
import io.github.izuloom.korda.workspace.WorkspaceException;
import io.github.izuloom.korda.workspace.WorkspaceRequest;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Durable control-plane storage for {@code control/registry.log} and content-addressed
 * {@code control/requests/<digest>.bin} objects.
 *
 * <p>Registry appends are serialized on a dedicated lock independently of per-slot logs. Never wait
 * on any actor while holding the registry lock.
 */
public final class SlotRegistry {
    private final Path controlDir;
    private final Path registryFile;
    private final Path requestsDir;
    private final String baseIdentity;
    private final TargetRef target;
    private final HostGuard guard;
    private final ReentrantLock lock = new ReentrantLock();

    private long sequence;
    private byte[] tailHash = MappingCodec.ZERO_HASH.clone();
    private final Map<String, RegistrySlotState> registered = new LinkedHashMap<>();

    /**
     * Binds a registry accessor to an already-validated control directory.
     *
     * @param controlDir validated {@code privateBase/control} directory
     * @param baseIdentity verified base directory identity
     * @param target host target tuple
     * @param guard host persistence and safety guard
     */
    public SlotRegistry(Path controlDir, String baseIdentity, TargetRef target, HostGuard guard) {
        this.controlDir = Objects.requireNonNull(controlDir, "controlDir");
        this.registryFile = controlDir.resolve("registry.log");
        this.requestsDir = controlDir.resolve("requests");
        this.baseIdentity = MappingCodec.validateIdentity(baseIdentity);
        this.target = Objects.requireNonNull(target, "target");
        this.guard = Objects.requireNonNull(guard, "guard");
    }

    /**
     * Initializes a brand-new {@code registry.log} with its header, forcing data, metadata, and
     * containing directory persistence.
     *
     * @param traceId correlation trace ID for error reporting
     */
    public void initializeFresh(String traceId) {
        lock.lock();
        try {
            byte[] header = MappingCodec.encodeRegistryHeader(baseIdentity, target);
            writeNewAndForce(registryFile, header, controlDir, traceId);
            this.sequence = 0L;
            this.tailHash = MappingCodec.ZERO_HASH.clone();
            this.registered.clear();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Verifies the registry header at host open time without loading frames yet.
     *
     * @param traceId correlation trace ID for error reporting
     */
    public void verifyHeaderOnly(String traceId) {
        lock.lock();
        try {
            if (!Files.isRegularFile(registryFile, LinkOption.NOFOLLOW_LINKS)) {
                throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
            }
            byte[] bytes = Files.readAllBytes(registryFile);
            MappingCodec.verifyRegistryHeader(bytes, baseIdentity, target);
        } catch (WorkspaceException ex) {
            throw ex;
        } catch (Exception ex) {
            throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Reads and strictly validates the entire {@code registry.log} header and frame chain,
     * rejecting duplicate registrations, unknown slots, or non-increasing watermarks.
     *
     * @param traceId correlation trace ID for error reporting
     * @return immutable map of hex slot digest to recovered registry state
     */
    public Map<String, RegistrySlotState> loadAndVerify(String traceId) {
        lock.lock();
        try {
            if (!Files.isRegularFile(registryFile, LinkOption.NOFOLLOW_LINKS)) {
                throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
            }
            byte[] fileBytes = Files.readAllBytes(registryFile);
            int offset = MappingCodec.verifyRegistryHeader(fileBytes, baseIdentity, target);
            List<MappingCodec.ParsedFrame> frames = MappingCodec.readFrames(fileBytes, offset);

            Map<String, RegistrySlotState> stateMap = new LinkedHashMap<>();
            long lastSeq = 0L;
            byte[] lastHash = MappingCodec.ZERO_HASH.clone();

            for (MappingCodec.ParsedFrame frame : frames) {
                if (frame.tag() == MappingCodec.TAG_REGISTER) {
                    if (frame.payload().length != 32) {
                        throw new IllegalArgumentException("invalid register payload length");
                    }
                    byte[] slotDigest = frame.payload();
                    String slotHex = MappingCodec.toHex(slotDigest);
                    if (stateMap.containsKey(slotHex)) {
                        throw new IllegalArgumentException("duplicate slot registration");
                    }
                    stateMap.put(slotHex, new RegistrySlotState(slotHex, slotDigest, 0L, null));
                } else if (frame.tag() == MappingCodec.TAG_ADVANCE) {
                    if (frame.payload().length != 72) {
                        throw new IllegalArgumentException("invalid advance payload length");
                    }
                    byte[] slotDigest = Arrays.copyOfRange(frame.payload(), 0, 32);
                    long generation = readLongBE(frame.payload(), 32);
                    byte[] reqDigest = Arrays.copyOfRange(frame.payload(), 40, 72);
                    if (generation <= 0L) {
                        throw new IllegalArgumentException("non-positive registry generation");
                    }
                    String slotHex = MappingCodec.toHex(slotDigest);
                    RegistrySlotState prior = stateMap.get(slotHex);
                    if (prior == null) {
                        throw new IllegalArgumentException("advance for unregistered slot");
                    }
                    if (generation <= prior.generation()) {
                        throw new IllegalArgumentException("non-increasing registry watermark");
                    }
                    stateMap.put(slotHex, new RegistrySlotState(slotHex, slotDigest, generation, reqDigest));
                } else {
                    throw new IllegalArgumentException("unknown registry tag");
                }
                lastSeq = frame.sequence();
                lastHash = frame.fullHash();
            }

            this.sequence = lastSeq;
            this.tailHash = lastHash;
            this.registered.clear();
            this.registered.putAll(stateMap);
            return Map.copyOf(stateMap);
        } catch (WorkspaceException ex) {
            throw ex;
        } catch (Exception ex) {
            throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Registers a new slot once in {@code registry.log} after its empty slot log header has been
     * persisted.
     *
     * @param slotDigest 32-byte slot digest
     * @param traceId correlation trace ID
     */
    public void appendRegister(byte[] slotDigest, String traceId) {
        String slotHex = MappingCodec.toHex(slotDigest);
        lock.lock();
        try {
            if (registered.containsKey(slotHex)) {
                return;
            }
            byte[] payload = MappingCodec.encodeRegistryRegisterPayload(slotDigest);
            appendFrameLocked(MappingCodec.TAG_REGISTER, payload, traceId);
            registered.put(slotHex, new RegistrySlotState(slotHex, slotDigest, 0L, null));
        } finally {
            lock.unlock();
        }
    }

    /**
     * Appends and forces an {@code ADVANCE} frame recording a strictly higher generation watermark
     * and canonical request digest for an already-registered slot.
     *
     * @param slotDigest 32-byte slot digest
     * @param generation strictly positive generation exceeding the prior watermark
     * @param requestDigest 32-byte canonical WS-A request digest
     * @param traceId correlation trace ID
     */
    public void appendAdvance(byte[] slotDigest, long generation, byte[] requestDigest, String traceId) {
        String slotHex = MappingCodec.toHex(slotDigest);
        lock.lock();
        try {
            RegistrySlotState prior = registered.get(slotHex);
            if (prior == null || generation <= prior.generation()) {
                throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
            }
            byte[] payload = MappingCodec.encodeRegistryAdvancePayload(slotDigest, generation, requestDigest);
            appendFrameLocked(MappingCodec.TAG_ADVANCE, payload, traceId);
            registered.put(slotHex, new RegistrySlotState(slotHex, slotDigest, generation, requestDigest));
        } finally {
            lock.unlock();
        }
    }

    /**
     * Persists exact canonical WS-A request bytes into {@code control/requests/<digest>.bin} using
     * temporary sibling write, force, digest verification, atomic install, and directory persistence.
     *
     * @param requestBytes canonical encoded request bytes
     * @param traceId correlation trace ID
     * @return raw 32-byte SHA-256 request digest
     */
    public byte[] persistRequest(byte[] requestBytes, String traceId) {
        if (requestBytes.length == 0 || requestBytes.length > MappingCodec.MAX_REQUEST_BYTES) {
            throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
        }
        byte[] digest = MappingCodec.sha256(requestBytes);
        String hex = MappingCodec.toHex(digest);
        Path targetFile = requestsDir.resolve(hex + ".bin");

        try {
            if (Files.exists(targetFile, LinkOption.NOFOLLOW_LINKS)) {
                if (!Files.isRegularFile(targetFile, LinkOption.NOFOLLOW_LINKS)) {
                    throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
                }
                byte[] existing = Files.readAllBytes(targetFile);
                if (!Arrays.equals(existing, requestBytes)) {
                    throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
                }
                return digest;
            }

            Path temp = requestsDir.resolve("tmp-" + hex + "-" + UUID.randomUUID() + ".bin");
            try {
                writeNewAndForce(temp, requestBytes, requestsDir, traceId);
                byte[] written = Files.readAllBytes(temp);
                if (!Arrays.equals(MappingCodec.sha256(written), digest) || !Arrays.equals(written, requestBytes)) {
                    throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
                }
                try {
                    Files.move(temp, targetFile, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException ex) {
                    Files.move(temp, targetFile);
                } catch (IOException ex) {
                    if (Files.isRegularFile(targetFile, LinkOption.NOFOLLOW_LINKS)) {
                        byte[] existing = Files.readAllBytes(targetFile);
                        if (Arrays.equals(existing, requestBytes)) {
                            Files.deleteIfExists(temp);
                            return digest;
                        }
                    }
                    throw ex;
                }
                persistDirectory(requestsDir, traceId);
                return digest;
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (WorkspaceException ex) {
            throw ex;
        } catch (Exception ex) {
            throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
        }
    }

    /**
     * Loads and strictly verifies a persisted canonical request object against {@code requestDigest}.
     *
     * @param requestDigest expected raw 32-byte SHA-256 digest
     * @param traceId correlation trace ID
     * @return decoded validated {@link WorkspaceRequest}
     */
    public WorkspaceRequest loadRequest(byte[] requestDigest, String traceId) {
        String hex = MappingCodec.toHex(requestDigest);
        Path file = requestsDir.resolve(hex + ".bin");
        try {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
            }
            long size = Files.size(file);
            if (size <= 0L || size > MappingCodec.MAX_REQUEST_BYTES) {
                throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
            }
            byte[] bytes = Files.readAllBytes(file);
            if (!Arrays.equals(MappingCodec.sha256(bytes), requestDigest)) {
                throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
            }
            return MappingCodec.decodeRequest(bytes);
        } catch (WorkspaceException ex) {
            throw ex;
        } catch (Exception ex) {
            throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
        }
    }

    /**
     * Returns the current verified sequence number of {@code registry.log}.
     *
     * @return sequence number
     */
    public long sequence() {
        lock.lock();
        try {
            return sequence;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns a copy of the latest verified full-frame hash of {@code registry.log}.
     *
     * @return 32-byte hash
     */
    public byte[] tailHash() {
        lock.lock();
        try {
            return tailHash.clone();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns an immutable snapshot of all currently registered slot records in the registry.
     *
     * @return map of slot hex to registry slot state
     */
    public Map<String, RegistrySlotState> snapshotRegistered() {
        lock.lock();
        try {
            return new HashMap<>(registered);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Appends and forces one encoded frame to {@code registry.log} while holding {@link #lock}.
     *
     * @param tag registry frame tag (1 or 2)
     * @param payload encoded frame payload
     * @param traceId correlation trace ID
     */
    private void appendFrameLocked(int tag, byte[] payload, String traceId) {
        long nextSeq = sequence + 1L;
        byte[] frame = MappingCodec.encodeFrame(nextSeq, tailHash, tag, payload);
        byte[] nextHash = MappingCodec.sha256(frame);
        appendAndForce(registryFile, frame, traceId);
        this.sequence = nextSeq;
        this.tailHash = nextHash;
    }

    /**
     * Writes a brand-new file with owner-only permissions, forces data and metadata, and persists
     * its containing directory.
     *
     * @param file target file path
     * @param bytes bytes to write
     * @param parentDir containing directory to persist
     * @param traceId correlation trace ID
     */
    private void writeNewAndForce(Path file, byte[] bytes, Path parentDir, String traceId) {
        try {
            try (FileChannel ch = JobTree.openNewPrivateFile(file)) {
                writeFully(ch, bytes);
                ch.force(true);
            }
            persistDirectory(parentDir, traceId);
        } catch (WorkspaceException ex) {
            throw ex;
        } catch (Exception ex) {
            throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
        }
    }

    /**
     * Appends {@code frame} to an existing log file and forces both file data and metadata.
     *
     * @param file target log file
     * @param frame complete encoded frame bytes
     * @param traceId correlation trace ID
     */
    static void appendAndForce(Path file, byte[] frame, String traceId) {
        try (FileChannel ch = FileChannel.open(
                file, StandardOpenOption.WRITE, StandardOpenOption.APPEND, LinkOption.NOFOLLOW_LINKS)) {
            writeFully(ch, frame);
            ch.force(true);
        } catch (Exception ex) {
            throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
        }
    }

    /**
     * Invokes {@link HostGuard#persist(Path)} and maps any failure to {@code STORE_UNAVAILABLE}.
     *
     * @param dir directory to persist
     * @param traceId correlation trace ID
     */
    private void persistDirectory(Path dir, String traceId) {
        try {
            guard.persist(dir);
        } catch (Exception ex) {
            throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
        }
    }

    /**
     * Writes all bytes from {@code data} to {@code ch}.
     *
     * @param ch open writable channel
     * @param data bytes to write
     * @throws IOException if writing fails
     */
    static void writeFully(FileChannel ch, byte[] data) throws IOException {
        ByteBuffer buf = ByteBuffer.wrap(data);
        while (buf.hasRemaining()) {
            ch.write(buf);
        }
    }

    /**
     * Reads a big-endian 64-bit signed integer from {@code buf} at {@code off}.
     *
     * @param buf source bytes
     * @param off byte offset
     * @return decoded long
     */
    private static long readLongBE(byte[] buf, int off) {
        return (((long) buf[off] & 0xFFL) << 56)
                | (((long) buf[off + 1] & 0xFFL) << 48)
                | (((long) buf[off + 2] & 0xFFL) << 40)
                | (((long) buf[off + 3] & 0xFFL) << 32)
                | (((long) buf[off + 4] & 0xFFL) << 24)
                | (((long) buf[off + 5] & 0xFFL) << 16)
                | (((long) buf[off + 6] & 0xFFL) << 8)
                | ((long) buf[off + 7] & 0xFFL);
    }

    /**
     * Recovered per-slot watermark entry tracked inside {@code registry.log}.
     *
     * @param slotHex 64-character lowercase hex slot digest
     * @param slotDigest raw 32-byte slot digest
     * @param generation highest recorded generation (0 if never advanced)
     * @param requestDigest raw 32-byte request digest for {@code generation} (null if never advanced)
     */
    public record RegistrySlotState(
            String slotHex,
            byte[] slotDigest,
            long generation,
            byte[] requestDigest) {
        /**
         * Defensively clones binary arrays.
         */
        public RegistrySlotState {
            slotDigest = slotDigest.clone();
            requestDigest = requestDigest == null ? null : requestDigest.clone();
        }
    }
}
