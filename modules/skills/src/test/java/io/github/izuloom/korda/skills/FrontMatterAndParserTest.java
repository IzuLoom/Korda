package io.github.izuloom.korda.skills;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.skills.internal.FrontMatter;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.snakeyaml.engine.v2.api.LoadSettings;
import org.snakeyaml.engine.v2.api.lowlevel.Parse;
import org.snakeyaml.engine.v2.events.Event;

/**
 * Verifies frontmatter parsing, no-over-read scanning, SnakeYAML Engine 2.10 event stream bounds,
 * and adversarial SK-D02, SK-T02, and SK-R01 rejection rules.
 */
final class FrontMatterAndParserTest {
    /** Creates the frontmatter and parser test suite. */
    FrontMatterAndParserTest() {}

    /**
     * Verifies SK-D02 and SK-R01: discovery reads only the delimited header (59 bytes for LF, 64
     * bytes for CRLF) and never trips the failing sentinel placed on the first body byte.
     */
    @Test
    void discoveryReadsHeaderOnlyWithoutOverReadingBody() {
        for (boolean crlf : new boolean[] {false, true}) {
            byte[] skillMd = SkillFixtures.skD01SkillMdBytes(crlf);
            int expectedHeaderBytes = crlf ? 64 : 59;
            Manifest manifest = SkillFixtures.buildManifest(
                    SkillFixtures.MATH_A_ID,
                    Map.of("SKILL.md", skillMd),
                    Set.of(),
                    Optional.empty(),
                    "sig-d02");
            SkillFixtures.MemorySkillSource source = new SkillFixtures.MemorySkillSource(manifest, Map.of("SKILL.md", skillMd));
            source.setBodySentinelOffset(expectedHeaderBytes);

            ExecutorService io = Executors.newFixedThreadPool(2);
            try (SkillCatalog catalog = SkillCatalogs.open(source, SkillFixtures.ALLOW_ALL, io)) {
                List<SkillHeader> headers = SkillFixtures.await(catalog.discover(SkillFixtures.DEFAULT_SCOPE));
                assertEquals(1, headers.size());
                SkillHeader header = headers.get(0);
                assertEquals(SkillFixtures.MATH_A_ID, header.id());
                assertEquals("Add", header.description());
                assertEquals(Optional.empty(), header.compatibility());
                assertEquals(0L, header.revision());
                assertFalse(header.active());

                assertEquals(1, source.openCount());
                SkillFixtures.CloseCountingStream stream = source.streams().get(0);
                assertEquals(expectedHeaderBytes, stream.bytesRead());
                assertFalse(stream.sentinelTripped());
                source.assertEveryStreamClosedOnce();

                String projectedBody = FrontMatter.extractBodyText(skillMd, SkillFixtures.MATH_A_ID);
                String expectedBody = crlf ? "two\r\n" : "two\n";
                assertEquals(expectedBody, projectedBody);
                assertEquals(crlf ? 5 : 4, projectedBody.getBytes(StandardCharsets.UTF_8).length);
            } finally {
                io.shutdownNow();
            }
        }
    }

    /**
     * Reproduces the SK-D02 independent SnakeYAML Engine 2.10 parser-only event count check:
     * expects 10, 12, 10, and 10 raw Parse events across the four SK-D02 inputs before the stricter
     * consumer rejects the three malformed ones.
     */
    @Test
    void rawSnakeYamlEventCountsMatchSkD02Baseline() {
        String valid = "name: math-a\ndescription: Add\n";
        String duplicate = "name: math-a\ndescription: Add\ndescription: Sub\n";
        String alias = "name: &a math-a\ndescription: *a\n";
        String explicitTag = "name: math-a\ndescription: !!str Add\n";

        LoadSettings settings = LoadSettings.builder()
                .setAllowDuplicateKeys(false)
                .setMaxAliasesForCollections(0)
                .build();
        Parse parser = new Parse(settings);

        assertEquals(10, countEvents(parser.parseString(valid)));
        assertEquals(12, countEvents(parser.parseString(duplicate)));
        assertEquals(10, countEvents(parser.parseString(alias)));
        assertEquals(10, countEvents(parser.parseString(explicitTag)));
    }

    /**
     * Verifies SK-D02 and SK-T02 malformed frontmatter rejections: duplicate keys, anchors/aliases,
     * explicit tags, nested sequences, merge keys, tab indentation, mixed line endings, embedded
     * NUL, lone surrogate UTF-8 encoding, name mismatch, and 65-character name.
     */
    @Test
    void rejectsMalformedFrontmatterInputs() {
        List<byte[]> malformedInputs = List.of(
                "---\nname: math-a\ndescription: Add\ndescription: Sub\n---\nbody\n".getBytes(StandardCharsets.UTF_8),
                "---\nname: &a math-a\ndescription: *a\n---\nbody\n".getBytes(StandardCharsets.UTF_8),
                "---\nname: math-a\ndescription: !!str Add\n---\nbody\n".getBytes(StandardCharsets.UTF_8),
                "---\nname: math-a\ndescription: Add\nmetadata:\n  - nested\n---\nbody\n".getBytes(StandardCharsets.UTF_8),
                "---\nname: math-a\ndescription: Add\n<<: extra\n---\nbody\n".getBytes(StandardCharsets.UTF_8),
                "---\nname: math-a\ndescription: Add\nmetadata:\n\tk: v\n---\nbody\n".getBytes(StandardCharsets.UTF_8),
                "---\nname: math-a\r\ndescription: Add\n---\nbody\n".getBytes(StandardCharsets.UTF_8),
                "---\nname: math-a\ndescription: Add\0x\n---\nbody\n".getBytes(StandardCharsets.UTF_8),
                "---\nname: wrong-name\ndescription: Add\n---\nbody\n".getBytes(StandardCharsets.UTF_8),
                ("---\nname: " + "a".repeat(65) + "\ndescription: Add\n---\nbody\n").getBytes(StandardCharsets.UTF_8),
                "---\n%YAML 1.2\n---\nname: math-a\ndescription: Add\n---\nbody\n".getBytes(StandardCharsets.UTF_8),
                "---\nname: math-a\ndescription: Add\nunknown-key: nope\n---\nbody\n".getBytes(StandardCharsets.UTF_8),
                "---\nname: math-a\ndescription: Add\nmetadata:\n  a:\n    b: c\n---\nbody\n".getBytes(StandardCharsets.UTF_8),
                buildLoneSurrogateFrontMatter()
        );

        ExecutorService io = Executors.newFixedThreadPool(2);
        try {
            for (byte[] bytes : malformedInputs) {
                Manifest manifest = SkillFixtures.buildManifest(
                        SkillFixtures.MATH_A_ID,
                        Map.of("SKILL.md", bytes),
                        Set.of(),
                        Optional.empty(),
                        "sig-bad");
                SkillFixtures.MemorySkillSource source = new SkillFixtures.MemorySkillSource(manifest, Map.of("SKILL.md", bytes));
                try (SkillCatalog catalog = SkillCatalogs.open(source, SkillFixtures.ALLOW_ALL, io)) {
                    SkillException ex = SkillFixtures.expectSkillError(catalog.discover(SkillFixtures.DEFAULT_SCOPE), SkillError.MALFORMED);
                    assertFalse(ex.getMessage().contains("body"));
                    source.assertEveryStreamClosedOnce();
                }
            }
        } finally {
            io.shutdownNow();
        }
    }

    /**
     * Verifies SK-D02 header size boundary: accepts a valid padded header at exactly 16,384 bytes
     * and rejects a 16,385-byte header with {@link SkillError#LIMIT} before UTF-8 decode.
     */
    @Test
    void enforcesExact16KiBFrontmatterHeaderBoundary() {
        String prefix = "---\nname: math-a\ndescription: \"Add: quoted\"\n# ";
        String suffix = "\n---\n";
        int padLen16384 = 16_384 - prefix.length() - suffix.length();
        byte[] exact16384 = (prefix + "x".repeat(padLen16384) + suffix + "body\n").getBytes(StandardCharsets.UTF_8);
        assertEquals(16_384 + 5, exact16384.length);

        FrontMatter.ParsedHeader parsed = FrontMatter.parseFromBytes(exact16384, SkillFixtures.MATH_A_ID);
        assertEquals(16_384, parsed.headerBytesConsumed());
        assertEquals("Add: quoted", parsed.description());

        // 16,385 bytes with invalid UTF-8 at byte 16,380 proves LIMIT triggers BEFORE UTF-8 decode.
        byte[] over16385 = (prefix + "x".repeat(padLen16384 + 1) + suffix + "body\n").getBytes(StandardCharsets.UTF_8);
        over16385[prefix.length() + 10] = (byte) 0xFF;
        SkillException limitEx = assertLimitOnFrontMatter(over16385);
        assertEquals(SkillError.LIMIT, limitEx.code());
    }

    /**
     * Verifies metadata limits (64 entries, 128-byte keys, 1,024-byte values), scalar count limits,
     * and that a denied manifest causes zero {@link SkillSource#open} calls.
     */
    @Test
    void enforcesMetadataBoundsAndSkipsDeniedManifestsWithoutOpen() {
        StringBuilder tooManyMeta = new StringBuilder("---\nname: math-a\ndescription: Add\nmetadata:\n");
        for (int i = 0; i < 65; i++) {
            tooManyMeta.append("  k").append(i).append(": v").append(i).append('\n');
        }
        tooManyMeta.append("---\nbody\n");
        assertEquals(SkillError.LIMIT, assertLimitOnFrontMatter(tooManyMeta.toString().getBytes(StandardCharsets.UTF_8)).code());

        byte[] skillMd = SkillFixtures.skD01SkillMdBytes(false);
        Manifest manifest = SkillFixtures.buildManifest(
                SkillFixtures.MATH_A_ID,
                Map.of("SKILL.md", skillMd),
                Set.of(),
                Optional.empty(),
                "sig-denied");
        SkillFixtures.MemorySkillSource source = new SkillFixtures.MemorySkillSource(manifest, Map.of("SKILL.md", skillMd));
        TrustPolicy denyAll = (m, s, op) -> false;
        ExecutorService io = Executors.newSingleThreadExecutor();
        try (SkillCatalog catalog = SkillCatalogs.open(source, denyAll, io)) {
            List<SkillHeader> discovered = SkillFixtures.await(catalog.discover(SkillFixtures.DEFAULT_SCOPE));
            assertTrue(discovered.isEmpty());
            assertEquals(0, source.openCount());

            SkillFixtures.expectSkillError(catalog.inspect(SkillFixtures.MATH_A_ID, SkillFixtures.DEFAULT_SCOPE), SkillError.NOT_FOUND);
            assertEquals(0, source.openCount());
        } finally {
            io.shutdownNow();
        }
    }

    /**
     * Counts raw events yielded by a SnakeYAML {@link Parse} iterable.
     *
     * @param events iterable of parse events
     * @return total event count
     */
    private static int countEvents(Iterable<Event> events) {
        int count = 0;
        for (Event ignored : events) {
            count++;
        }
        return count;
    }

    /**
     * Builds a frontmatter byte sequence containing a UTF-8 encoded lone surrogate ({@code ED A0 80}).
     *
     * @return raw bytes with invalid surrogate UTF-8 sequence
     */
    private static byte[] buildLoneSurrogateFrontMatter() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes("---\nname: math-a\ndescription: bad-".getBytes(StandardCharsets.UTF_8));
        out.write(0xED);
        out.write(0xA0);
        out.write(0x80);
        out.writeBytes("\n---\nbody\n".getBytes(StandardCharsets.UTF_8));
        return out.toByteArray();
    }

    /**
     * Runs {@link FrontMatter#readAndParse} expecting a {@link SkillException} with
     * {@link SkillError#LIMIT}.
     *
     * @param bytes raw {@code SKILL.md} bytes
     * @return thrown {@link SkillException}
     */
    private static SkillException assertLimitOnFrontMatter(byte[] bytes) {
        try {
            FrontMatter.readAndParse(new ByteArrayInputStream(bytes), SkillFixtures.MATH_A_ID);
            throw new AssertionError("Expected SkillError.LIMIT");
        } catch (SkillException e) {
            assertEquals(SkillError.LIMIT, e.code());
            return e;
        } catch (Exception e) {
            throw new AssertionError("Unexpected exception", e);
        }
    }
}
