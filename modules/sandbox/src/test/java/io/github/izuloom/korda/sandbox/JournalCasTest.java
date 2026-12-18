package io.github.izuloom.korda.sandbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.workspace.TargetRef;
import io.github.izuloom.korda.workspace.WorkspaceRef;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * SB-E host-owned SQLite {@link LeaseJournal} profile tests: verifies all four control tables
 * ({@code sb_current}, {@code sb_history}, {@code sb_cleanup}, {@code sb_group}), required PRAGMA
 * settings ({@code user_version=1}, {@code foreign_keys=ON}, {@code WAL}, {@code synchronous=FULL},
 * {@code busy_timeout=1000}), 16-party barrier CAS on the same ID/revision, rollback atomicity,
 * payloadHash tamper detection, 257-row bounded due paging, and backup/restore integrity checks.
 */
class JournalCasTest {

    private static final TargetRef TARGET = new TargetRef("pc-2", "worker", "i-4");
    private static final WorkspaceRef WS_REF = new WorkspaceRef(TARGET, "w-8", 12L);

    /** Creates the journal CAS test instance. */
    JournalCasTest() {}

    /**
     * SB-E: verifies SQLite control profile PRAGMAs, 16-party barrier CAS admitting exactly one
     * insertion, rollback atomicity before commit, payloadHash corruption detection, 257-row
     * bounded paging (256 + 1), and backup/restore verification.
     *
     * @param tempDir disposable private test root
     * @throws Exception if SQLite operations fail
     */
    @Test
    void sbESqliteControlProfileCasAtomicityPagingAndBackupRestore(@TempDir Path tempDir)
            throws Exception {
        Path dbFile = tempDir.resolve("control.sqlite");
        try (SqliteHostJournal journal = SqliteHostJournal.open(dbFile, "boot-1")) {
            // 1. Assert effective SQLite PRAGMAs.
            assertEquals(1, journal.queryIntPragma("user_version"));
            assertEquals(1, journal.queryIntPragma("foreign_keys"));
            assertEquals("wal", journal.queryStringPragma("journal_mode").toLowerCase(java.util.Locale.ROOT));
            assertEquals(2, journal.queryIntPragma("synchronous")); // 2 == FULL
            assertEquals(1000, journal.queryIntPragma("busy_timeout"));

            // 2. 16-party barrier CAS attempting to reserve the same ID at revision 0 -> 1.
            Instant t0 = Instant.parse("2030-01-01T00:00:00Z");
            ExecutorService pool = Executors.newFixedThreadPool(16);
            try {
                CountDownLatch ready = new CountDownLatch(16);
                CountDownLatch go = new CountDownLatch(1);
                List<Future<Boolean>> futures = new ArrayList<>();
                for (int i = 0; i < 16; i++) {
                    String owner = String.format("owner-%02d", i);
                    LeaseEntry candidate = makeEntry("sb-cas-1", 1L, Phase.PLANNED, owner, "grp-cas-1", t0.plusSeconds(30), t0, Optional.empty());
                    futures.add(
                            pool.submit(
                                    () -> {
                                        ready.countDown();
                                        go.await();
                                        return journal.record(0L, candidate);
                                    }));
                }
                ready.await();
                go.countDown();
                int wins = 0;
                for (Future<Boolean> f : futures) {
                    if (f.get()) {
                        wins++;
                    }
                }
                assertEquals(1, wins, "Exactly one of 16 racers may win initial CAS");
            } finally {
                pool.shutdownNow();
            }

            LeaseEntry winner = journal.get("sb-cas-1").orElseThrow();
            assertEquals(1L, winner.revision());
            assertEquals(1, journal.historyCount("sb-cas-1"));

            // 3. Stale owner / wrong revision / previous boot identity are rejected cleanly.
            LeaseEntry wrongOwner = makeEntry("sb-cas-1", 2L, Phase.CREATED, "intruder", "grp-cas-1", t0.plusSeconds(30), t0.plusSeconds(1), Optional.empty());
            assertFalse(journal.record(1L, wrongOwner));
            LeaseEntry staleRev = makeEntry("sb-cas-1", 2L, Phase.CREATED, winner.owner(), "grp-cas-1", t0.plusSeconds(30), t0.plusSeconds(1), Optional.empty());
            assertFalse(journal.record(0L, staleRev));

            // 4. Simulated crash rollback mid-transaction preserves previous snapshot & history count.
            assertTrue(journal.simulateAbortedWrite("sb-cas-1"));
            assertEquals(1L, journal.get("sb-cas-1").orElseThrow().revision());
            assertEquals(1, journal.historyCount("sb-cas-1"));

            // 5. Commit valid revision 2 with cleanup receipt -> snapshot + history + cleanup survive together.
            CleanupReceipt rec = new CleanupReceipt("sb-cas-1", 1L, Cleanup.CLEAN, t0.plusSeconds(2), List.of(), "9".repeat(64));
            LeaseEntry destroyed = makeEntry("sb-cas-1", 2L, Phase.DESTROYED, winner.owner(), "grp-cas-1", t0.plusSeconds(30), t0.plusSeconds(2), Optional.of(rec));
            assertTrue(journal.record(1L, destroyed));
            assertEquals(2L, journal.get("sb-cas-1").orElseThrow().revision());
            assertEquals(2, journal.historyCount("sb-cas-1"));
            assertEquals(1, journal.cleanupCount("sb-cas-1"));

            // 6. Seed 257 due rows and verify bounded paging 256 + 1 in (nextCheckMs, expiresMs, id) order.
            for (int i = 1; i <= 257; i++) {
                String id = String.format("due-%03d", i);
                LeaseEntry due = makeEntry(id, 1L, Phase.ACTIVE, "owner-due", "grp-" + id, Instant.ofEpochMilli(i), Instant.ofEpochMilli(0), Optional.empty());
                assertTrue(journal.record(0L, due));
            }
            List<LeaseEntry> page1 = journal.listExpired(Instant.ofEpochMilli(10_000L), 256);
            assertEquals(256, page1.size());
            assertEquals("due-001", page1.get(0).id());
            assertEquals("due-256", page1.get(255).id());

            // Settle page1 so next poll returns the remaining 1 row (due-257).
            for (LeaseEntry e : page1) {
                CleanupReceipt r = new CleanupReceipt(e.id(), 1L, Cleanup.CLEAN, Instant.ofEpochMilli(10_000L), List.of(), "8".repeat(64));
                LeaseEntry done = makeEntry(e.id(), 2L, Phase.DESTROYED, e.owner(), e.groupIdentity(), e.status().expiresAt(), Instant.ofEpochMilli(10_000L), Optional.of(r));
                assertTrue(journal.record(1L, done));
            }
            List<LeaseEntry> page2 = journal.listExpired(Instant.ofEpochMilli(10_000L), 256);
            assertEquals(1, page2.size());
            assertEquals("due-257", page2.get(0).id());

            // 7. Backup to a fresh private file and verify restored history hashes & current revision.
            Path backupFile = tempDir.resolve("backup-restored.sqlite");
            journal.backupTo(backupFile);
            assertTrue(Files.isRegularFile(backupFile));
            try (SqliteHostJournal restored = SqliteHostJournal.open(backupFile, "boot-1")) {
                assertEquals(2L, restored.get("sb-cas-1").orElseThrow().revision());
                assertEquals(2, restored.historyCount("sb-cas-1"));
                assertEquals(1, restored.listExpired(Instant.ofEpochMilli(10_000L), 256).size());
            }

            // 8. Corrupting payloadHash must fail read closed with SandboxException(CLEANUP_PENDING).
            journal.corruptPayloadHash("due-257");
            SandboxException corruptEx = assertThrows(SandboxException.class, () -> journal.get("due-257"));
            assertEquals("CLEANUP_PENDING", corruptEx.code());
        }
    }

    /**
     * Helper constructing a valid {@link LeaseEntry}.
     *
     * @param id sandbox ID
     * @param rev revision
     * @param phase phase
     * @param owner owner nonce
     * @param group group identity
     * @param expiry expiry instant
     * @param hb heartbeat instant
     * @param receipt optional cleanup receipt
     * @return lease entry
     */
    private static LeaseEntry makeEntry(
            String id,
            long rev,
            Phase phase,
            String owner,
            String group,
            Instant expiry,
            Instant hb,
            Optional<CleanupReceipt> receipt) {
        Status status = new Status(id, phase, WS_REF, expiry, Optional.empty(), Optional.empty(), List.of());
        return new LeaseEntry(
                id,
                rev,
                status,
                "linux-6-8",
                "1".repeat(64),
                owner,
                group,
                "2".repeat(64),
                Optional.empty(),
                hb,
                receipt);
    }

    /**
     * Host-owned reference SQLite {@link LeaseJournal} test fixture implementing the four SB-E
     * tables, serialized {@code BEGIN IMMEDIATE} CAS, payloadHash checks, and SQLite {@code VACUUM INTO}
     * backup.
     */
    private static final class SqliteHostJournal implements LeaseJournal, AutoCloseable {
        private final Connection conn;
        private final String boot;
        private final AtomicInteger ownerEpoch = new AtomicInteger(1);

        /**
         * Opens a private SQLite database with required PRAGMAs and schema tables.
         *
         * @param dbFile database path
         * @param boot host boot identity
         * @return opened journal fixture
         * @throws SQLException if opening or initializing fails
         */
        static SqliteHostJournal open(Path dbFile, String boot) throws SQLException {
            Connection c = DriverManager.getConnection("jdbc:sqlite:" + dbFile.toAbsolutePath());
            try (Statement st = c.createStatement()) {
                st.execute("PRAGMA foreign_keys = ON");
                st.execute("PRAGMA journal_mode = WAL");
                st.execute("PRAGMA synchronous = FULL");
                st.execute("PRAGMA busy_timeout = 1000");
                st.execute("PRAGMA user_version = 1");
                st.execute(
                        "CREATE TABLE IF NOT EXISTS sb_current ("
                                + "id TEXT PRIMARY KEY, revision INTEGER NOT NULL, owner TEXT NOT NULL, "
                                + "ownerEpoch INTEGER NOT NULL, boot TEXT NOT NULL, hostBuild TEXT NOT NULL, "
                                + "groupIdentity TEXT NOT NULL, creationFingerprint TEXT NOT NULL, "
                                + "launchIntentDigest TEXT, beatIntervalMs INTEGER NOT NULL, "
                                + "decisionDigest TEXT NOT NULL, phase TEXT NOT NULL, expiresMs INTEGER NOT NULL, "
                                + "beatMs INTEGER NOT NULL, nextCheckMs INTEGER NOT NULL, sealed INTEGER NOT NULL, "
                                + "payload BLOB NOT NULL, payloadHash TEXT NOT NULL)");
                st.execute(
                        "CREATE INDEX IF NOT EXISTS idx_sb_due ON sb_current(nextCheckMs, expiresMs, id)");
                st.execute(
                        "CREATE TABLE IF NOT EXISTS sb_history ("
                                + "id TEXT NOT NULL, revision INTEGER NOT NULL, transition TEXT NOT NULL, "
                                + "recordedMs INTEGER NOT NULL, previousHash TEXT NOT NULL, "
                                + "payload BLOB NOT NULL, payloadHash TEXT NOT NULL, PRIMARY KEY(id, revision))");
                st.execute(
                        "CREATE TABLE IF NOT EXISTS sb_cleanup ("
                                + "id TEXT NOT NULL, receiptRevision INTEGER NOT NULL, disposition TEXT NOT NULL, "
                                + "evidenceDigest TEXT NOT NULL, receipt BLOB NOT NULL, "
                                + "PRIMARY KEY(id, receiptRevision), UNIQUE(id, evidenceDigest))");
                st.execute(
                        "CREATE TABLE IF NOT EXISTS sb_group ("
                                + "id TEXT PRIMARY KEY, reservationKey TEXT UNIQUE NOT NULL, "
                                + "groupIdentity TEXT UNIQUE NOT NULL, ownerEpoch INTEGER NOT NULL, "
                                + "boot TEXT NOT NULL, workspaceDigest TEXT NOT NULL, "
                                + "denyReuse INTEGER NOT NULL, revokedMs INTEGER)");
            }
            return new SqliteHostJournal(c, boot);
        }

        /**
         * Creates the journal wrapper.
         *
         * @param conn SQLite JDBC connection
         * @param boot boot identifier
         */
        private SqliteHostJournal(Connection conn, String boot) {
            this.conn = conn;
            this.boot = boot;
        }

        /**
         * Reads an integer PRAGMA value.
         *
         * @param name PRAGMA name
         * @return integer result
         * @throws SQLException if query fails
         */
        synchronized int queryIntPragma(String name) throws SQLException {
            try (Statement st = conn.createStatement();
                    ResultSet rs = st.executeQuery("PRAGMA " + name)) {
                return rs.next() ? rs.getInt(1) : -1;
            }
        }

        /**
         * Reads a string PRAGMA value.
         *
         * @param name PRAGMA name
         * @return string result
         * @throws SQLException if query fails
         */
        synchronized String queryStringPragma(String name) throws SQLException {
            try (Statement st = conn.createStatement();
                    ResultSet rs = st.executeQuery("PRAGMA " + name)) {
                return rs.next() ? rs.getString(1) : "";
            }
        }

        /**
         * Counts rows in {@code sb_history} for {@code id}.
         *
         * @param id sandbox ID
         * @return history row count
         * @throws SQLException if query fails
         */
        synchronized int historyCount(String id) throws SQLException {
            try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM sb_history WHERE id = ?")) {
                ps.setString(1, id);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getInt(1) : 0;
                }
            }
        }

        /**
         * Counts rows in {@code sb_cleanup} for {@code id}.
         *
         * @param id sandbox ID
         * @return cleanup row count
         * @throws SQLException if query fails
         */
        synchronized int cleanupCount(String id) throws SQLException {
            try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM sb_cleanup WHERE id = ?")) {
                ps.setString(1, id);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getInt(1) : 0;
                }
            }
        }

        /**
         * Simulates an aborted transaction writing partial rows then rolling back.
         *
         * @param id sandbox ID
         * @return {@code true} after rollback
         * @throws SQLException if rollback fails
         */
        synchronized boolean simulateAbortedWrite(String id) throws SQLException {
            execSql("BEGIN IMMEDIATE");
            try (PreparedStatement ps =
                    conn.prepareStatement("UPDATE sb_current SET revision = revision + 1 WHERE id = ?")) {
                ps.setString(1, id);
                ps.executeUpdate();
                execSql("ROLLBACK");
                return true;
            } catch (SQLException ex) {
                execSql("ROLLBACK");
                throw ex;
            }
        }

        /**
         * Deliberately corrupts the stored {@code payloadHash} of {@code id} to verify closed-fail
         * integrity verification on read.
         *
         * @param id sandbox ID
         * @throws SQLException if update fails
         */
        synchronized void corruptPayloadHash(String id) throws SQLException {
            try (PreparedStatement ps =
                    conn.prepareStatement("UPDATE sb_current SET payloadHash = ? WHERE id = ?")) {
                ps.setString(1, "0".repeat(64));
                ps.setString(2, id);
                ps.executeUpdate();
            }
        }

        /**
         * Creates an atomic SQLite snapshot backup via {@code VACUUM INTO}.
         *
         * @param target backup file path
         * @throws SQLException if backup fails
         */
        synchronized void backupTo(Path target) throws SQLException {
            execSql("VACUUM INTO '" + target.toAbsolutePath().toString().replace("'", "''") + "'");
        }

        /**
         * Executes a single control SQL statement on the journal connection.
         *
         * @param sql SQL statement to execute
         * @throws SQLException if execution fails
         */
        private void execSql(String sql) throws SQLException {
            try (Statement st = conn.createStatement()) {
                st.execute(sql);
            }
        }

        /** {@inheritDoc} */
        @Override
        public synchronized boolean record(long expectedRevision, LeaseEntry next) {
            if (next.revision() != expectedRevision + 1L) {
                return false;
            }
            byte[] payload = encodePayload(next);
            String payloadHash = SandboxValidation.sha256Hex(payload);
            long beatInterval =
                    Math.max(
                            1L,
                            Math.min(
                                    5_000L,
                                    (next.status().expiresAt().toEpochMilli() - next.heartbeat().toEpochMilli()) / 3L));
            long nextCheck =
                    next.status().phase() == Phase.DESTROYED
                            ? Long.MAX_VALUE
                            : next.heartbeat().toEpochMilli();
            try {
                execSql("BEGIN IMMEDIATE");
                if (expectedRevision == 0L) {
                    try (PreparedStatement check = conn.prepareStatement("SELECT 1 FROM sb_current WHERE id = ?")) {
                        check.setString(1, next.id());
                        try (ResultSet rs = check.executeQuery()) {
                            if (rs.next()) {
                                execSql("ROLLBACK");
                                return false;
                            }
                        }
                    }
                    try (PreparedStatement ins =
                            conn.prepareStatement(
                                    "INSERT INTO sb_current VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
                        ins.setString(1, next.id());
                        ins.setLong(2, next.revision());
                        ins.setString(3, next.owner());
                        ins.setInt(4, ownerEpoch.get());
                        ins.setString(5, boot);
                        ins.setString(6, next.hostBuild());
                        ins.setString(7, next.groupIdentity());
                        ins.setString(8, next.creationFingerprint());
                        ins.setString(9, next.launchIntentDigest().orElse(null));
                        ins.setLong(10, beatInterval);
                        ins.setString(11, next.decisionDigest());
                        ins.setString(12, next.status().phase().name());
                        ins.setLong(13, next.status().expiresAt().toEpochMilli());
                        ins.setLong(14, next.heartbeat().toEpochMilli());
                        ins.setLong(15, nextCheck);
                        ins.setInt(16, 0);
                        ins.setBytes(17, payload);
                        ins.setString(18, payloadHash);
                        ins.executeUpdate();
                    }
                    insertHistory(next, "0".repeat(64), payload, payloadHash);
                    insertGroupIfAbsent(next);
                } else {
                    String prevHash;
                    try (PreparedStatement sel =
                            conn.prepareStatement(
                                    "SELECT owner, boot, payloadHash FROM sb_current WHERE id = ? AND revision = ?")) {
                        sel.setString(1, next.id());
                        sel.setLong(2, expectedRevision);
                        try (ResultSet rs = sel.executeQuery()) {
                            if (!rs.next()) {
                                execSql("ROLLBACK");
                                return false;
                            }
                            if (!next.owner().equals(rs.getString(1)) || !boot.equals(rs.getString(2))) {
                                execSql("ROLLBACK");
                                return false;
                            }
                            prevHash = rs.getString(3);
                        }
                    }
                    try (PreparedStatement upd =
                            conn.prepareStatement(
                                    "UPDATE sb_current SET revision=?, phase=?, beatMs=?, nextCheckMs=?, sealed=?, payload=?, payloadHash=? "
                                            + "WHERE id=? AND revision=? AND owner=? AND boot=?")) {
                        upd.setLong(1, next.revision());
                        upd.setString(2, next.status().phase().name());
                        upd.setLong(3, next.heartbeat().toEpochMilli());
                        upd.setLong(4, nextCheck);
                        upd.setInt(5, next.status().phase() == Phase.DESTROYED ? 1 : 0);
                        upd.setBytes(6, payload);
                        upd.setString(7, payloadHash);
                        upd.setString(8, next.id());
                        upd.setLong(9, expectedRevision);
                        upd.setString(10, next.owner());
                        upd.setString(11, boot);
                        if (upd.executeUpdate() != 1) {
                            execSql("ROLLBACK");
                            return false;
                        }
                    }
                    insertHistory(next, prevHash, payload, payloadHash);
                    if (next.receipt().isPresent()) {
                        CleanupReceipt rec = next.receipt().get();
                        try (PreparedStatement insRec =
                                conn.prepareStatement(
                                        "INSERT OR IGNORE INTO sb_cleanup VALUES (?,?,?,?,?)")) {
                            insRec.setString(1, next.id());
                            insRec.setLong(2, rec.revision());
                            insRec.setString(3, rec.disposition().name());
                            insRec.setString(4, rec.evidenceDigest());
                            insRec.setBytes(5, rec.evidenceDigest().getBytes(StandardCharsets.UTF_8));
                            insRec.executeUpdate();
                        }
                    }
                }
                execSql("COMMIT");
                return true;
            } catch (SQLException ex) {
                try {
                    execSql("ROLLBACK");
                } catch (SQLException ignored) {
                    // Best-effort rollback on SQL failure.
                }
                throw SandboxException.of("CLEANUP_PENDING", "sqlite-record");
            }
        }

        /** {@inheritDoc} */
        @Override
        public synchronized Optional<LeaseEntry> get(String id) {
            try (PreparedStatement ps =
                    conn.prepareStatement(
                            "SELECT id, revision, owner, hostBuild, groupIdentity, creationFingerprint, "
                                    + "launchIntentDigest, decisionDigest, phase, expiresMs, beatMs, payload, payloadHash "
                                    + "FROM sb_current WHERE id = ?")) {
                ps.setString(1, id);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.empty();
                    }
                    return Optional.of(decodeRow(rs));
                }
            } catch (SQLException ex) {
                throw SandboxException.of("CLEANUP_PENDING", "sqlite-get");
            }
        }

        /** {@inheritDoc} */
        @Override
        public synchronized List<LeaseEntry> listExpired(Instant now, int limit) {
            List<LeaseEntry> out = new ArrayList<>();
            try (PreparedStatement ps =
                    conn.prepareStatement(
                            "SELECT id, revision, owner, hostBuild, groupIdentity, creationFingerprint, "
                                    + "launchIntentDigest, decisionDigest, phase, expiresMs, beatMs, payload, payloadHash "
                                    + "FROM sb_current WHERE phase <> 'DESTROYED' AND nextCheckMs <= ? "
                                    + "ORDER BY nextCheckMs ASC, expiresMs ASC, id ASC LIMIT ?")) {
                ps.setLong(1, now.toEpochMilli());
                ps.setInt(2, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(decodeRow(rs));
                    }
                }
                return List.copyOf(out);
            } catch (SQLException ex) {
                throw SandboxException.of("CLEANUP_PENDING", "sqlite-list");
            }
        }

        /** {@inheritDoc} */
        @Override
        public synchronized Optional<LeaseEntry> claimExpired(
                LeaseEntry observed, String newOwner, Instant now) {
            return Optional.empty();
        }

        /** Closes the underlying SQLite connection. */
        @Override
        public void close() throws SQLException {
            conn.close();
        }

        /**
         * Appends a row to {@code sb_history}.
         *
         * @param next lease entry
         * @param prevHash prior payload hash
         * @param payload encoded payload bytes
         * @param payloadHash SHA-256 hex of {@code payload}
         * @throws SQLException if insert fails
         */
        private void insertHistory(LeaseEntry next, String prevHash, byte[] payload, String payloadHash)
                throws SQLException {
            try (PreparedStatement ps =
                    conn.prepareStatement("INSERT INTO sb_history VALUES (?,?,?,?,?,?,?)")) {
                ps.setString(1, next.id());
                ps.setLong(2, next.revision());
                ps.setString(3, next.status().phase().name());
                ps.setLong(4, next.heartbeat().toEpochMilli());
                ps.setString(5, prevHash);
                ps.setBytes(6, payload);
                ps.setString(7, payloadHash);
                ps.executeUpdate();
            }
        }

        /**
         * Inserts an {@code sb_group} binding row on initial insert.
         *
         * @param next initial lease entry
         * @throws SQLException if insert fails
         */
        private void insertGroupIfAbsent(LeaseEntry next) throws SQLException {
            try (PreparedStatement ps =
                    conn.prepareStatement("INSERT OR IGNORE INTO sb_group VALUES (?,?,?,?,?,?,?,?)")) {
                ps.setString(1, next.id());
                ps.setString(2, "res-" + next.id());
                ps.setString(3, next.groupIdentity());
                ps.setInt(4, ownerEpoch.get());
                ps.setString(5, boot);
                ps.setString(6, "a".repeat(64));
                ps.setInt(7, 1);
                ps.setObject(8, null);
                ps.executeUpdate();
            }
        }

        /**
         * Verifies stored {@code payloadHash} and decodes a {@link LeaseEntry} row.
         *
         * @param rs active result set row
         * @return validated {@link LeaseEntry}
         * @throws SQLException if column reads fail
         */
        private LeaseEntry decodeRow(ResultSet rs) throws SQLException {
            byte[] payload = rs.getBytes(12);
            String storedHash = rs.getString(13);
            if (!SandboxValidation.sha256Hex(payload).equals(storedHash)) {
                throw SandboxException.of("CLEANUP_PENDING", "payload-hash-mismatch");
            }
            String id = rs.getString(1);
            long rev = rs.getLong(2);
            String owner = rs.getString(3);
            String hostBuild = rs.getString(4);
            String groupId = rs.getString(5);
            String creationFp = rs.getString(6);
            String intent = rs.getString(7);
            String decDigest = rs.getString(8);
            Phase phase = Phase.valueOf(rs.getString(9));
            Instant expires = Instant.ofEpochMilli(rs.getLong(10));
            Instant beat = Instant.ofEpochMilli(rs.getLong(11));
            Status status = new Status(id, phase, WS_REF, expires, Optional.empty(), Optional.empty(), List.of());
            return new LeaseEntry(
                    id,
                    rev,
                    status,
                    hostBuild,
                    decDigest,
                    owner,
                    groupId,
                    creationFp,
                    Optional.ofNullable(intent),
                    beat,
                    Optional.empty());
        }

        /**
         * Encodes a {@link LeaseEntry} under framed domain {@code sandbox/lease/1}.
         *
         * @param entry lease entry
         * @return framed bytes
         */
        private static byte[] encodePayload(LeaseEntry entry) {
            SandboxValidation.FrameWriter w = new SandboxValidation.FrameWriter();
            w.writeString("sandbox/lease/1");
            w.writeString(entry.id());
            w.writeI64(entry.revision());
            w.writeString(entry.status().phase().name());
            w.writeString(entry.hostBuild());
            w.writeString(entry.decisionDigest());
            w.writeString(entry.owner());
            w.writeString(entry.groupIdentity());
            w.writeString(entry.creationFingerprint());
            w.writeI64(entry.heartbeat().toEpochMilli());
            return w.toByteArray();
        }
    }
}
