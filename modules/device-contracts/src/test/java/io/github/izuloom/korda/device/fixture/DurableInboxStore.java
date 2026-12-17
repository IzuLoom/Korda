package io.github.izuloom.korda.device.fixture;

import io.github.izuloom.korda.device.Ack;
import io.github.izuloom.korda.device.DeviceException;
import io.github.izuloom.korda.device.Problem;
import io.github.izuloom.korda.device.Receipt;
import io.github.izuloom.korda.device.internal.FieldLimits;
import io.github.izuloom.korda.device.internal.ReceiptRules;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Pure-JDK file-backed durable receipt inbox with atomic fsync-and-rename commit boundaries and a
 * child-process runner for DEV-D09 crash-cut verification without any external database driver.
 */
public final class DurableInboxStore {
    private final Path stateFile;

    /**
     * Opens a durable inbox backed by {@code stateFile} in an isolated temporary directory.
     *
     * @param stateFile path to the durable state file
     */
    public DurableInboxStore(Path stateFile) {
        this.stateFile = Objects.requireNonNull(stateFile, "stateFile");
    }

    /**
     * Reads the persisted snapshot of all streams from disk.
     *
     * @return persisted stream state map keyed by stream ID
     * @throws IOException if the durable file cannot be read
     */
    public synchronized Snapshot readSnapshot() throws IOException {
        if (!Files.exists(stateFile)) {
            return new Snapshot(new TreeMap<>(), new HashMap<>());
        }
        List<String> lines = Files.readAllLines(stateFile, StandardCharsets.UTF_8);
        Map<String, StreamRecord> streams = new TreeMap<>();
        Map<String, Receipt> byReceiptId = new HashMap<>();
        for (String line : lines) {
            if (line.isBlank()) {
                continue;
            }
            String[] parts = line.split("\t", -1);
            if ("S".equals(parts[0])) {
                String streamId = parts[1];
                long through = Long.parseLong(parts[2]);
                boolean quarantined = Boolean.parseBoolean(parts[3]);
                streams.put(streamId, new StreamRecord(through, quarantined, new TreeMap<>()));
            } else if ("R".equals(parts[0])) {
                String streamId = parts[1];
                long seq = Long.parseLong(parts[2]);
                String receiptId = parts[3];
                long revision = Long.parseLong(parts[4]);
                String digest = parts[5];
                byte[] payload = Base64.getUrlDecoder().decode(parts[6]);
                Receipt receipt = new Receipt(streamId, seq, receiptId, revision, digest, payload);
                StreamRecord sr = streams.computeIfAbsent(
                        streamId, k -> new StreamRecord(0L, false, new TreeMap<>()));
                sr.rows.put(seq, receipt);
                byReceiptId.put(receiptId + ":" + revision, receipt);
            }
        }
        return new Snapshot(streams, byReceiptId);
    }

    /**
     * Executes a single receipt commit transaction, optionally halting the JVM abruptly immediately
     * before the atomic commit rename (simulating a pre-commit crash) or immediately after the
     * atomic commit rename (simulating a post-commit crash before Ack delivery).
     *
     * @param receipt receipt to persist
     * @param crashMode {@code "NONE"}, {@code "BEFORE_COMMIT"} or {@code "AFTER_COMMIT"}
     * @return committed contiguous {@link Ack}
     * @throws IOException if durable storage fails
     */
    public synchronized Ack accept(Receipt receipt, String crashMode) throws IOException {
        Objects.requireNonNull(receipt, "receipt");
        Snapshot snap = readSnapshot();
        StreamRecord sr = snap.streams.computeIfAbsent(
                receipt.streamId(), k -> new StreamRecord(0L, false, new TreeMap<>()));
        if (sr.quarantined) {
            throw new DeviceException(new Problem(
                    "IDEMPOTENCY_CONFLICT", "Stream is quarantined", false, 0L, "trace-inbox"));
        }
        Receipt existingBySeq = sr.rows.get(receipt.seq());
        Receipt existingById = snap.byReceiptId.get(receipt.receiptId() + ":" + receipt.revision());
        if (existingBySeq != null || existingById != null) {
            Receipt existing = existingBySeq != null ? existingBySeq : existingById;
            if (ReceiptRules.isExactDuplicate(existing, receipt)) {
                if ("BEFORE_COMMIT".equals(crashMode)) {
                    Runtime.getRuntime().halt(99);
                }
                if ("AFTER_COMMIT".equals(crashMode)) {
                    Runtime.getRuntime().halt(98);
                }
                return new Ack(receipt.streamId(), sr.through);
            }
            sr.quarantined = true;
            persistAtomically(snap, "NONE");
            throw new DeviceException(new Problem(
                    "IDEMPOTENCY_CONFLICT", "Conflicting receipt quarantined stream", false, 0L, "trace-inbox"));
        }

        long sparseBytes = 0L;
        for (Map.Entry<Long, Receipt> e : sr.rows.entrySet()) {
            if (e.getKey() > sr.through) {
                sparseBytes += e.getValue().payload().length;
            }
        }
        if (!ReceiptRules.withinSparseBounds(
                sr.through, receipt.seq(), sparseBytes, receipt.payload().length)) {
            throw new DeviceException(new Problem(
                    "BUSY", "Sparse receipt window exceeded", true, FieldLimits.DEFAULT_RETRY_AFTER_MS, "trace-inbox"));
        }

        sr.rows.put(receipt.seq(), receipt);
        snap.byReceiptId.put(receipt.receiptId() + ":" + receipt.revision(), receipt);
        sr.through = ReceiptRules.advanceContiguous(sr.through, sr.rows.keySet());
        persistAtomically(snap, crashMode);
        return new Ack(receipt.streamId(), sr.through);
    }

    /**
     * Writes the full snapshot to a temporary sibling file, fsyncs it, and atomically renames it
     * onto {@link #stateFile}.
     *
     * @param snap snapshot to persist
     * @param crashMode crash injection mode
     * @throws IOException if file I/O fails
     */
    private void persistAtomically(Snapshot snap, String crashMode) throws IOException {
        Files.createDirectories(stateFile.getParent());
        Path tmp = stateFile.resolveSibling(stateFile.getFileName() + ".pending");
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, StreamRecord> entry : snap.streams.entrySet()) {
            StreamRecord sr = entry.getValue();
            sb.append("S\t").append(entry.getKey()).append('\t').append(sr.through)
                    .append('\t').append(sr.quarantined).append('\n');
            for (Receipt r : sr.rows.values()) {
                sb.append("R\t").append(r.streamId()).append('\t').append(r.seq())
                        .append('\t').append(r.receiptId()).append('\t').append(r.revision())
                        .append('\t').append(r.digest()).append('\t')
                        .append(Base64.getUrlEncoder().withoutPadding().encodeToString(r.payload()))
                        .append('\n');
            }
        }
        byte[] encoded = sb.toString().getBytes(StandardCharsets.UTF_8);
        try (FileChannel ch = FileChannel.open(
                tmp,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE)) {
            ByteBuffer buf = ByteBuffer.wrap(encoded);
            while (buf.hasRemaining()) {
                ch.write(buf);
            }
            ch.force(true);
        }
        if ("BEFORE_COMMIT".equals(crashMode)) {
            Runtime.getRuntime().halt(99);
        }
        Files.move(tmp, stateFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        if ("AFTER_COMMIT".equals(crashMode)) {
            Runtime.getRuntime().halt(98);
        }
    }

    /**
     * Child-process entry point executed by {@code DevD09Test} to simulate hard process termination
     * at exact transaction boundaries.
     *
     * @param args {@code [stateFile, streamId, seq, receiptId, revision, payloadBase64Url, crashMode]}
     * @throws Exception if durable I/O fails
     */
    public static void main(String[] args) throws Exception {
        Path file = Path.of(args[0]);
        String streamId = args[1];
        long seq = Long.parseLong(args[2]);
        String receiptId = args[3];
        long revision = Long.parseLong(args[4]);
        byte[] payload = Base64.getUrlDecoder().decode(args[5]);
        String digest = io.github.izuloom.korda.device.internal.IntentDigest.sha256Hex(payload);
        String crashMode = args[6];
        DurableInboxStore store = new DurableInboxStore(file);
        Ack ack = store.accept(new Receipt(streamId, seq, receiptId, revision, digest, payload), crashMode);
        System.out.println("ACK:" + ack.streamId() + ":" + ack.through());
    }

    /**
     * Durable snapshot of all persisted streams and unique receipt entries.
     */
    public static final class Snapshot {
        private final Map<String, StreamRecord> streams;
        private final Map<String, Receipt> byReceiptId;

        /**
         * Creates a persisted snapshot view.
         *
         * @param streams stream map
         * @param byReceiptId receipt unique index
         */
        Snapshot(Map<String, StreamRecord> streams, Map<String, Receipt> byReceiptId) {
            this.streams = streams;
            this.byReceiptId = byReceiptId;
        }

        /**
         * Returns the durable contiguous committed watermark for {@code streamId}.
         *
         * @param streamId stream identifier
         * @return committed contiguous prefix, or {@code 0} when absent
         */
        public long through(String streamId) {
            StreamRecord sr = streams.get(streamId);
            return sr == null ? 0L : sr.through;
        }

        /**
         * Returns the number of unique persisted receipt rows for {@code streamId}.
         *
         * @param streamId stream identifier
         * @return persisted row count
         */
        public int uniqueRows(String streamId) {
            StreamRecord sr = streams.get(streamId);
            return sr == null ? 0 : sr.rows.size();
        }

        /**
         * Returns whether {@code streamId} has been quarantined due to a conflicting duplicate.
         *
         * @param streamId stream identifier
         * @return {@code true} if quarantined
         */
        public boolean quarantined(String streamId) {
            StreamRecord sr = streams.get(streamId);
            return sr != null && sr.quarantined;
        }
    }

    /**
     * Mutable per-stream state within a loaded snapshot.
     */
    private static final class StreamRecord {
        long through;
        boolean quarantined;
        final Map<Long, Receipt> rows;

        /**
         * Creates a per-stream record.
         *
         * @param through contiguous prefix
         * @param quarantined quarantine flag
         * @param rows persisted rows keyed by sequence
         */
        StreamRecord(long through, boolean quarantined, Map<Long, Receipt> rows) {
            this.through = through;
            this.quarantined = quarantined;
            this.rows = rows;
        }
    }
}
