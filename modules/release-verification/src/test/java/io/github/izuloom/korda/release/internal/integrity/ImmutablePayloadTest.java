package io.github.izuloom.korda.release.internal.integrity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.release.CandidateSet;
import io.github.izuloom.korda.release.Decision;
import io.github.izuloom.korda.release.FileEntry;
import io.github.izuloom.korda.release.ReportWriter;
import io.github.izuloom.korda.release.Verdict;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies R07, R08, and R24: canonical candidate digests, one-byte tamper detection, inventory
 * ordering stability, symlink/hardlink/extra-file/case-collision rejection, and create-only atomic
 * report publication preserving preexisting files.
 */
final class ImmutablePayloadTest {

    private static final String COMMIT = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String ABC_SHA = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
    private static final String ABC_CAND_DIGEST = "3863eda2cf47a5dbbfb759e4a405c606ae0828eac21bac2d31d4e80d1e86129a";
    private static final String ABD_CAND_DIGEST = "12c90069d51f5648d556c416d9512959378401cda7fac0ad1f4b93d0dd2eb170";

    /** Reproduces exact R07 and R24 manifest digests for bytes {@code abc} and {@code abd}. */
    @Test
    void reproducesGoldenCandidateDigestsAndDetectsMutation(@TempDir Path tempDir) throws IOException {
        Path root1 = Files.createDirectories(tempDir.resolve("root1"));
        Path f1 = root1.resolve("x/a/1/a-1.jar");
        Files.createDirectories(f1.getParent());
        Files.write(f1, new byte[] {0x61, 0x62, 0x63});

        FileEntry e1 = new FileEntry("x/a/1/a-1.jar", "x:a:1", "", 3L, ABC_SHA);
        CandidateSet cs1 = CandidateSet.manifest("rel1", COMMIT, root1, List.of(e1));
        assertEquals(ABC_CAND_DIGEST, cs1.digest());

        // Mutate final byte to 0x64 ('d'): old manifest MUST fail.
        Path root2 = Files.createDirectories(tempDir.resolve("root2"));
        Path f2 = root2.resolve("x/a/1/a-1.jar");
        Files.createDirectories(f2.getParent());
        Files.write(f2, new byte[] {0x61, 0x62, 0x64});
        assertThrows(IllegalArgumentException.class,
                () -> CandidateSet.manifest("rel1", COMMIT, root2, List.of(e1)));

        // Recomputed entry produces exact second golden digest.
        String abdSha = CanonicalDigest.sha256Hex(new byte[] {0x61, 0x62, 0x64});
        FileEntry e2 = new FileEntry("x/a/1/a-1.jar", "x:a:1", "", 3L, abdSha);
        CandidateSet cs2 = CandidateSet.manifest("rel1", COMMIT, root2, List.of(e2));
        assertEquals(ABD_CAND_DIGEST, cs2.digest());

        // Altered classifier changes digest.
        FileEntry eClass = new FileEntry("x/a/1/a-1.jar", "x:a:1", "sources", 3L, ABC_SHA);
        CandidateSet csClass = CandidateSet.manifest("rel1", COMMIT, root1, List.of(eClass));
        assertTrue(!csClass.digest().equals(ABC_CAND_DIGEST));
    }

    /** Verifies equivalent inventory reordering yields an identical manifest digest. */
    @Test
    void reorderedInventoryProducesIdenticalDigest(@TempDir Path tempDir) throws IOException {
        Path root = Files.createDirectories(tempDir.resolve("root"));
        Path a = root.resolve("a/one.jar");
        Path b = root.resolve("b/two.pom");
        Files.createDirectories(a.getParent());
        Files.createDirectories(b.getParent());
        Files.writeString(a, "abc", StandardCharsets.UTF_8);
        Files.writeString(b, "def", StandardCharsets.UTF_8);

        FileEntry ea = new FileEntry("a/one.jar", "x:one:1.0.0", "", 3L, ABC_SHA);
        FileEntry eb = new FileEntry("b/two.pom", "x:one:1.0.0", "", 3L, CanonicalDigest.sha256Hex("def"));

        CandidateSet c1 = CandidateSet.manifest("rel1", COMMIT, root, List.of(ea, eb));
        CandidateSet c2 = CandidateSet.manifest("rel1", COMMIT, root, List.of(eb, ea));
        assertEquals(c1, c2);
        assertEquals(List.of(ea, eb), c1.entries());
    }

    /** Rejects unexpected extra products, symlinks, hard-link aliases, and case collisions (R08/R24). */
    @Test
    void rejectsExtraFilesSymlinksHardLinksAndCaseCollisions(@TempDir Path tempDir) throws IOException {
        // Extra file in root.
        Path extraRoot = Files.createDirectories(tempDir.resolve("extra"));
        Path p = extraRoot.resolve("x/a/1/a-1.jar");
        Files.createDirectories(p.getParent());
        Files.writeString(p, "abc", StandardCharsets.UTF_8);
        Files.writeString(extraRoot.resolve("x/a/1/extra.jar"), "xyz", StandardCharsets.UTF_8);
        FileEntry e1 = new FileEntry("x/a/1/a-1.jar", "x:a:1", "", 3L, ABC_SHA);
        assertThrows(IllegalArgumentException.class,
                () -> CandidateSet.manifest("rel1", COMMIT, extraRoot, List.of(e1)));

        // Symlink inside candidate root.
        Path symRoot = Files.createDirectories(tempDir.resolve("sym"));
        Path outside = Files.writeString(tempDir.resolve("outside.jar"), "abc", StandardCharsets.UTF_8);
        Path linkPath = symRoot.resolve("x/a/1/a-1.jar");
        Files.createDirectories(linkPath.getParent());
        Files.createSymbolicLink(linkPath, outside);
        assertThrows(IllegalArgumentException.class,
                () -> CandidateSet.manifest("rel1", COMMIT, symRoot, List.of(e1)));

        // Hard-link alias inside candidate root.
        Path hardRoot = Files.createDirectories(tempDir.resolve("hard"));
        Path orig = hardRoot.resolve("a.jar");
        Path alias = hardRoot.resolve("b.jar");
        Files.writeString(orig, "abc", StandardCharsets.UTF_8);
        Files.createLink(alias, orig);
        FileEntry ea = new FileEntry("a.jar", "x:a:1", "", 3L, ABC_SHA);
        FileEntry eb = new FileEntry("b.jar", "x:b:1", "", 3L, ABC_SHA);
        assertThrows(IllegalArgumentException.class,
                () -> CandidateSet.manifest("rel1", COMMIT, hardRoot, List.of(ea, eb)));

        // Case-folded collision.
        Path caseRoot = Files.createDirectories(tempDir.resolve("case"));
        Files.writeString(caseRoot.resolve("File.jar"), "abc", StandardCharsets.UTF_8);
        Files.writeString(caseRoot.resolve("file.jar"), "abc", StandardCharsets.UTF_8);
        FileEntry ec1 = new FileEntry("File.jar", "x:a:1", "", 3L, ABC_SHA);
        FileEntry ec2 = new FileEntry("file.jar", "x:b:1", "", 3L, ABC_SHA);
        assertThrows(IllegalArgumentException.class,
                () -> CandidateSet.manifest("rel1", COMMIT, caseRoot, List.of(ec1, ec2)));
    }

    /** Verifies create-only exclusive report writing preserves preexisting output on collision (R24). */
    @Test
    void exclusiveWriterRejectsPreexistingOutputAndPreservesBytes(@TempDir Path tempDir) throws IOException {
        Path out = tempDir.resolve("report.json");
        Decision dec = new Decision(Verdict.INCOMPLETE, List.of(), CanonicalDigest.evidenceArrayDigest(List.of()));
        ReportWriter writer = ReportWriter.standard();
        writer.writeJson(out, dec, List.of());
        byte[] original = Files.readAllBytes(out);

        assertThrows(FileAlreadyExistsException.class, () -> writer.writeJson(out, dec, List.of()));
        assertEquals(new String(original, StandardCharsets.UTF_8), Files.readString(out, StandardCharsets.UTF_8));
    }
}
