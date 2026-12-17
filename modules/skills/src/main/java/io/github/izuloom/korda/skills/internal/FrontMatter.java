package io.github.izuloom.korda.skills.internal;

import io.github.izuloom.korda.skills.SkillError;
import io.github.izuloom.korda.skills.SkillException;
import io.github.izuloom.korda.skills.SkillId;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import org.snakeyaml.engine.v2.api.LoadSettings;
import org.snakeyaml.engine.v2.api.lowlevel.Parse;
import org.snakeyaml.engine.v2.events.DocumentEndEvent;
import org.snakeyaml.engine.v2.events.DocumentStartEvent;
import org.snakeyaml.engine.v2.events.Event;
import org.snakeyaml.engine.v2.events.MappingEndEvent;
import org.snakeyaml.engine.v2.events.MappingStartEvent;
import org.snakeyaml.engine.v2.events.ScalarEvent;
import org.snakeyaml.engine.v2.events.StreamEndEvent;
import org.snakeyaml.engine.v2.events.StreamStartEvent;
import org.snakeyaml.engine.v2.exceptions.YamlEngineException;

/**
 * Bounded, no-over-read frontmatter scanner and strict SnakeYAML Engine 2.10 event-stream parser
 * for {@code SKILL.md} headers.
 *
 * <p>Reads exactly through the closing {@code ---} delimiter line break one byte at a time so
 * discovery and inspection never consume instruction body bytes. Enforces HNS-01 byte limits,
 * uniform LF or CRLF endings, strict UTF-8 decoding, and an explicit map-of-text YAML grammar with
 * no object construction, directives, anchors, aliases, tags, merge keys, lists, or duplicate keys.
 */
public final class FrontMatter {
    /** Maximum byte length of the complete delimited frontmatter header, inclusive of delimiters. */
    public static final int MAX_HEADER_BYTES = 16_384;

    /** Maximum number of SnakeYAML parse events permitted in one frontmatter header. */
    public static final int MAX_PARSE_EVENTS = 512;

    private static final Set<String> ALLOWED_ROOT_KEYS = Set.of(
            "name", "description", "compatibility", "license", "metadata", "allowed-tools"
    );

    /** Prevents instantiation of this stateless parser utility. */
    private FrontMatter() {
        throw new AssertionError("No instances");
    }

    /**
     * Parsed progressive-disclosure header extracted from a {@code SKILL.md} frontmatter block.
     *
     * @param name validated skill name matching the manifest identity
     * @param description nonblank skill description bounded to 1,024 Unicode scalar values
     * @param compatibility optional compatibility text bounded to 500 Unicode scalar values
     * @param metadata immutable sorted map of descriptive metadata entries
     * @param license optional descriptive license text
     * @param allowedTools optional descriptive allowed-tools text (never grants access)
     * @param headerBytesConsumed exact number of bytes consumed through the closing delimiter break
     * @param crlf whether the header used CRLF ({@code true}) or LF ({@code false}) line breaks
     */
    public record ParsedHeader(
            String name,
            String description,
            Optional<String> compatibility,
            Map<String, String> metadata,
            Optional<String> license,
            Optional<String> allowedTools,
            int headerBytesConsumed,
            boolean crlf) {
        /**
         * Defensively ensures immutable metadata map ownership on construction.
         */
        public ParsedHeader {
            metadata = metadata.isEmpty() ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
        }
    }

    /**
     * Raw delimited header bytes captured prior to UTF-8 decoding.
     *
     * @param interiorBytes raw bytes strictly between the opening and closing delimiters
     * @param totalBytesConsumed total bytes read from the stream including delimiters and line breaks
     * @param crlf whether CRLF line endings were used throughout the header
     */
    private record RawHeader(byte[] interiorBytes, int totalBytesConsumed, boolean crlf) {}

    /** Parser state machine phases for the constrained HNS-01 YAML subset. */
    private enum ParseState {
        /** Awaiting initial {@link StreamStartEvent}. */
        EXPECT_STREAM_START,
        /** Awaiting implicit single {@link DocumentStartEvent}. */
        EXPECT_DOC_START,
        /** Awaiting root {@link MappingStartEvent}. */
        EXPECT_ROOT_MAP_START,
        /** Awaiting root mapping key scalar or root {@link MappingEndEvent}. */
        ROOT_KEY,
        /** Awaiting scalar value or {@code metadata} mapping start. */
        ROOT_VALUE,
        /** Awaiting nested metadata key scalar or metadata {@link MappingEndEvent}. */
        META_KEY,
        /** Awaiting nested metadata value scalar. */
        META_VALUE,
        /** Awaiting implicit {@link DocumentEndEvent}. */
        EXPECT_DOC_END,
        /** Awaiting {@link StreamEndEvent}. */
        EXPECT_STREAM_END,
        /** Completed single stream with no trailing events allowed. */
        DONE
    }

    /**
     * Reads only the delimited frontmatter header from {@code stream} without over-reading into the
     * body, decodes strict UTF-8, and parses the constrained HNS-01 header schema.
     *
     * @param stream source stream positioned at byte zero of {@code SKILL.md}
     * @param id expected skill identity whose {@link SkillId#name()} must match frontmatter
     * @return the parsed header snapshot
     * @throws IOException if the underlying stream fails with an I/O error
     * @throws SkillException with {@link SkillError#LIMIT} or {@link SkillError#MALFORMED} on
     *     limit or syntax violations
     */
    public static ParsedHeader readAndParse(InputStream stream, SkillId id) throws IOException {
        RawHeader raw = scanHeaderBytes(stream, id);
        String interior = decodeStrictUtf8(raw.interiorBytes(), id);
        return parseInterior(interior, id, raw.totalBytesConsumed(), raw.crlf());
    }

    /**
     * Parses frontmatter from a complete verified {@code SKILL.md} byte array.
     *
     * @param skillMdBytes exact verified bytes of {@code SKILL.md}
     * @param id expected skill identity whose name must match frontmatter
     * @return the parsed header snapshot
     * @throws SkillException with {@link SkillError#LIMIT} or {@link SkillError#MALFORMED} on
     *     limit or syntax violations
     */
    public static ParsedHeader parseFromBytes(byte[] skillMdBytes, SkillId id) {
        try {
            return readAndParse(new ByteArrayInputStream(skillMdBytes), id);
        } catch (IOException e) {
            throw new SkillException(SkillError.IO, SkillValidation.safeDiagnostic(SkillError.IO, id, "Unexpected byte-stream failure"));
        }
    }

    /**
     * Projects the exact Markdown body bytes immediately following the delimited frontmatter header
     * without altering line endings.
     *
     * @param skillMdBytes complete verified bytes of {@code SKILL.md}
     * @param id expected skill identity
     * @return exact body UTF-8 string preserving original line endings
     * @throws SkillException if the frontmatter or body UTF-8 is invalid
     */
    public static String extractBodyText(byte[] skillMdBytes, SkillId id) {
        ParsedHeader header = parseFromBytes(skillMdBytes, id);
        int offset = header.headerBytesConsumed();
        byte[] bodyBytes = new byte[skillMdBytes.length - offset];
        System.arraycopy(skillMdBytes, offset, bodyBytes, 0, bodyBytes.length);
        return decodeStrictUtf8(bodyBytes, id);
    }

    /**
     * Scans byte-by-byte through the opening and closing {@code ---} delimiters, enforcing the
     * 16,384-byte limit before decode, consistent LF/CRLF endings, no NUL bytes, and no leading
     * tab indentation.
     *
     * @param stream source stream positioned at byte zero
     * @param id skill identity for safe diagnostics
     * @return scanned interior bytes and metadata
     * @throws IOException if reading from {@code stream} fails
     * @throws SkillException if header delimiters, line endings, or limits are violated
     */
    private static RawHeader scanHeaderBytes(InputStream stream, SkillId id) throws IOException {
        int totalBytes = 0;
        for (int i = 0; i < 3; i++) {
            int b = readOneByte(stream, id, ++totalBytes);
            if (b != '-') {
                throw malformed(id, "Missing opening frontmatter delimiter");
            }
        }
        int eolFirst = readOneByte(stream, id, ++totalBytes);
        boolean crlf;
        if (eolFirst == '\n') {
            crlf = false;
        } else if (eolFirst == '\r') {
            int eolSecond = readOneByte(stream, id, ++totalBytes);
            if (eolSecond != '\n') {
                throw malformed(id, "Malformed opening delimiter line ending");
            }
            crlf = true;
        } else {
            throw malformed(id, "Opening frontmatter delimiter must occupy its own line");
        }

        ByteArrayOutputStream interior = new ByteArrayOutputStream(256);
        ByteArrayOutputStream line = new ByteArrayOutputStream(128);

        while (true) {
            line.reset();
            while (true) {
                int b = readOneByte(stream, id, ++totalBytes);
                if (b == 0) {
                    throw malformed(id, "Frontmatter contains embedded NUL byte");
                }
                if (!crlf) {
                    if (b == '\r') {
                        throw malformed(id, "Frontmatter mixes LF and CRLF line endings");
                    }
                    if (b == '\n') {
                        break;
                    }
                    line.write(b);
                } else {
                    if (b == '\n') {
                        throw malformed(id, "Frontmatter mixes CRLF and LF line endings");
                    }
                    if (b == '\r') {
                        int next = readOneByte(stream, id, ++totalBytes);
                        if (next != '\n') {
                            throw malformed(id, "Frontmatter contains bare CR");
                        }
                        break;
                    }
                    line.write(b);
                }
            }

            byte[] lineBytes = line.toByteArray();
            if (lineBytes.length == 3
                    && lineBytes[0] == '-'
                    && lineBytes[1] == '-'
                    && lineBytes[2] == '-') {
                return new RawHeader(interior.toByteArray(), totalBytes, crlf);
            }

            rejectLeadingTabIndentation(lineBytes, id);
            interior.write(lineBytes);
            if (crlf) {
                interior.write('\r');
            }
            interior.write('\n');
        }
    }

    /**
     * Reads exactly one byte from {@code stream}, enforcing the 16,384-byte ceiling and rejecting
     * unexpected EOF before the closing delimiter.
     *
     * @param stream source input stream
     * @param id skill identity for safe diagnostics
     * @param nextTotalBytes candidate total byte count including this read
     * @return unsigned byte value {@code 0..255}
     * @throws IOException if the underlying stream throws
     * @throws SkillException with {@link SkillError#LIMIT} if {@code nextTotalBytes} exceeds 16,384
     *     or {@link SkillError#MALFORMED} on premature EOF
     */
    private static int readOneByte(InputStream stream, SkillId id, int nextTotalBytes) throws IOException {
        if (nextTotalBytes > MAX_HEADER_BYTES) {
            throw new SkillException(
                    SkillError.LIMIT,
                    SkillValidation.safeDiagnostic(SkillError.LIMIT, id, "Frontmatter exceeds 16384 bytes"));
        }
        int b = stream.read();
        if (b < 0) {
            throw malformed(id, "Unterminated skill frontmatter header");
        }
        return b;
    }

    /**
     * Rejects tab characters in leading indentation of an interior frontmatter line.
     *
     * @param lineBytes raw bytes of one interior line excluding line terminator
     * @param id skill identity for safe diagnostics
     */
    private static void rejectLeadingTabIndentation(byte[] lineBytes, SkillId id) {
        for (byte b : lineBytes) {
            if (b == '\t') {
                throw malformed(id, "Frontmatter uses tab indentation");
            }
            if (b != ' ') {
                break;
            }
        }
    }

    /**
     * Decodes UTF-8 bytes strictly, rejecting overlong encodings, invalid byte sequences, and
     * UTF-8 encoded lone surrogates.
     *
     * @param bytes raw UTF-8 input bytes
     * @param id skill identity for safe diagnostics
     * @return decoded string
     * @throws SkillException with {@link SkillError#MALFORMED} if decoding fails
     */
    private static String decodeStrictUtf8(byte[] bytes, SkillId id) {
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return decoder.decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            throw malformed(id, "Invalid UTF-8 encoding in skill frontmatter");
        }
    }

    /**
     * Parses the delimited frontmatter interior string using SnakeYAML Engine 2.10 low-level
     * {@link Parse} events under the strict HNS-01 state machine.
     *
     * @param interior strict UTF-8 decoded interior text
     * @param id expected skill identity
     * @param headerBytesConsumed exact bytes consumed including delimiters
     * @param crlf whether CRLF line endings were used
     * @return validated {@link ParsedHeader}
     */
    private static ParsedHeader parseInterior(
            String interior,
            SkillId id,
            int headerBytesConsumed,
            boolean crlf) {
        LoadSettings settings = LoadSettings.builder()
                .setAllowDuplicateKeys(false)
                .setAllowRecursiveKeys(false)
                .setMaxAliasesForCollections(0)
                .setCodePointLimit(MAX_HEADER_BYTES)
                .build();
        Parse parser = new Parse(settings);

        ParseState state = ParseState.EXPECT_STREAM_START;
        Set<String> seenRootKeys = new HashSet<>();
        Map<String, String> rootScalars = new LinkedHashMap<>();
        TreeMap<String, String> metadata = new TreeMap<>();
        String currentRootKey = null;
        String currentMetaKey = null;
        int eventCount = 0;

        try {
            for (Event event : parser.parseString(interior)) {
                eventCount++;
                if (eventCount > MAX_PARSE_EVENTS) {
                    throw new SkillException(
                            SkillError.LIMIT,
                            SkillValidation.safeDiagnostic(SkillError.LIMIT, id, "Frontmatter exceeds 512 parse events"));
                }
                switch (state) {
                    case EXPECT_STREAM_START -> {
                        if (!(event instanceof StreamStartEvent)) {
                            throw malformed(id, "Expected YAML stream start");
                        }
                        state = ParseState.EXPECT_DOC_START;
                    }
                    case EXPECT_DOC_START -> {
                        if (!(event instanceof DocumentStartEvent docStart)
                                || docStart.isExplicit()
                                || docStart.getSpecVersion().isPresent()
                                || !docStart.getTags().isEmpty()) {
                            throw malformed(id, "Unexpected YAML document directive or explicit marker");
                        }
                        state = ParseState.EXPECT_ROOT_MAP_START;
                    }
                    case EXPECT_ROOT_MAP_START -> {
                        if (!(event instanceof MappingStartEvent mapStart)
                                || mapStart.getAnchor().isPresent()
                                || mapStart.getTag().isPresent()) {
                            throw malformed(id, "Frontmatter root must be an untagged mapping");
                        }
                        state = ParseState.ROOT_KEY;
                    }
                    case ROOT_KEY -> {
                        if (event instanceof MappingEndEvent) {
                            state = ParseState.EXPECT_DOC_END;
                        } else if (event instanceof ScalarEvent keyEvent) {
                            rejectAnchorOrTag(keyEvent, id);
                            String key = keyEvent.getValue();
                            if ("<<".equals(key) || !ALLOWED_ROOT_KEYS.contains(key)) {
                                throw malformed(id, "Disallowed or unknown frontmatter key");
                            }
                            if (!seenRootKeys.add(key)) {
                                throw malformed(id, "Duplicate frontmatter key");
                            }
                            currentRootKey = key;
                            state = ParseState.ROOT_VALUE;
                        } else {
                            throw malformed(id, "Expected scalar root key in frontmatter");
                        }
                    }
                    case ROOT_VALUE -> {
                        if ("metadata".equals(currentRootKey)) {
                            if (!(event instanceof MappingStartEvent metaStart)
                                    || metaStart.getAnchor().isPresent()
                                    || metaStart.getTag().isPresent()) {
                                throw malformed(id, "Frontmatter metadata must be a single untagged map");
                            }
                            state = ParseState.META_KEY;
                        } else if (event instanceof ScalarEvent valueEvent) {
                            rejectAnchorOrTag(valueEvent, id);
                            rootScalars.put(currentRootKey, valueEvent.getValue());
                            currentRootKey = null;
                            state = ParseState.ROOT_KEY;
                        } else {
                            throw malformed(id, "Frontmatter field value must be a scalar string");
                        }
                    }
                    case META_KEY -> {
                        if (event instanceof MappingEndEvent) {
                            currentRootKey = null;
                            state = ParseState.ROOT_KEY;
                        } else if (event instanceof ScalarEvent metaKeyEvent) {
                            rejectAnchorOrTag(metaKeyEvent, id);
                            String metaKey = metaKeyEvent.getValue();
                            if (metaKey.isEmpty() || "<<".equals(metaKey)) {
                                throw malformed(id, "Invalid frontmatter metadata key");
                            }
                            if (metadata.containsKey(metaKey)) {
                                throw malformed(id, "Duplicate frontmatter metadata key");
                            }
                            if (metadata.size() >= SkillValidation.MAX_METADATA_ENTRIES) {
                                throw limit(id, "Frontmatter metadata exceeds 64 entries");
                            }
                            if (metaKey.getBytes(StandardCharsets.UTF_8).length > SkillValidation.MAX_METADATA_KEY_BYTES) {
                                throw limit(id, "Frontmatter metadata key exceeds 128 bytes");
                            }
                            currentMetaKey = metaKey;
                            state = ParseState.META_VALUE;
                        } else {
                            throw malformed(id, "Expected scalar metadata key");
                        }
                    }
                    case META_VALUE -> {
                        if (event instanceof ScalarEvent metaValEvent) {
                            rejectAnchorOrTag(metaValEvent, id);
                            String metaVal = metaValEvent.getValue();
                            if (metaVal.getBytes(StandardCharsets.UTF_8).length > SkillValidation.MAX_METADATA_VALUE_BYTES) {
                                throw limit(id, "Frontmatter metadata value exceeds 1024 bytes");
                            }
                            metadata.put(currentMetaKey, metaVal);
                            currentMetaKey = null;
                            state = ParseState.META_KEY;
                        } else {
                            throw malformed(id, "Frontmatter metadata value must be a scalar string");
                        }
                    }
                    case EXPECT_DOC_END -> {
                        if (!(event instanceof DocumentEndEvent docEnd) || docEnd.isExplicit()) {
                            throw malformed(id, "Unexpected YAML document end marker");
                        }
                        state = ParseState.EXPECT_STREAM_END;
                    }
                    case EXPECT_STREAM_END -> {
                        if (!(event instanceof StreamEndEvent)) {
                            throw malformed(id, "Trailing YAML document in frontmatter");
                        }
                        state = ParseState.DONE;
                    }
                    case DONE -> throw malformed(id, "Unexpected trailing YAML event");
                }
            }
        } catch (YamlEngineException e) {
            throw malformed(id, "Malformed YAML syntax in skill frontmatter");
        }

        if (state != ParseState.DONE) {
            throw malformed(id, "Incomplete YAML frontmatter structure");
        }

        String name = rootScalars.get("name");
        if (name == null || !SkillValidation.isValidSkillName(name) || !name.equals(id.name())) {
            throw malformed(id, "Frontmatter name missing, invalid, or mismatched with manifest");
        }

        String description = rootScalars.get("description");
        if (description == null || description.isBlank()) {
            throw malformed(id, "Frontmatter description is missing or blank");
        }
        int descScalars = countScalarsOrMalformed(description, id);
        if (descScalars > SkillValidation.MAX_DESCRIPTION_SCALARS) {
            throw limit(id, "Frontmatter description exceeds 1024 Unicode scalar values");
        }

        Optional<String> compatibility;
        if (rootScalars.containsKey("compatibility")) {
            String rawCompat = rootScalars.get("compatibility");
            if (rawCompat == null || rawCompat.isBlank()) {
                throw malformed(id, "Frontmatter compatibility must not be blank");
            }
            int compatScalars = countScalarsOrMalformed(rawCompat, id);
            if (compatScalars > SkillValidation.MAX_COMPATIBILITY_SCALARS) {
                throw limit(id, "Frontmatter compatibility exceeds 500 Unicode scalar values");
            }
            compatibility = Optional.of(rawCompat);
        } else {
            compatibility = Optional.empty();
        }

        Optional<String> license = Optional.ofNullable(rootScalars.get("license"));
        Optional<String> allowedTools = Optional.ofNullable(rootScalars.get("allowed-tools"));

        return new ParsedHeader(
                name,
                description,
                compatibility,
                metadata,
                license,
                allowedTools,
                headerBytesConsumed,
                crlf);
    }

    /**
     * Rejects any anchor or explicit tag on a YAML scalar event.
     *
     * @param event scalar event to inspect
     * @param id skill identity for safe diagnostics
     */
    private static void rejectAnchorOrTag(ScalarEvent event, SkillId id) {
        if (event.getAnchor().isPresent() || event.getTag().isPresent()) {
            throw malformed(id, "Anchors and explicit YAML tags are forbidden");
        }
    }

    /**
     * Counts Unicode scalar values in a decoded field, translating NUL or surrogate errors to
     * {@link SkillError#MALFORMED}.
     *
     * @param text field value to inspect
     * @param id skill identity for safe diagnostics
     * @return Unicode scalar count
     */
    private static int countScalarsOrMalformed(String text, SkillId id) {
        try {
            return SkillValidation.countScalarsCheckingNulAndSurrogates(text, "frontmatter");
        } catch (IllegalArgumentException e) {
            throw malformed(id, "Frontmatter field contains invalid characters");
        }
    }

    /**
     * Constructs a sanitized {@link SkillError#MALFORMED} exception.
     *
     * @param id skill identity for safe diagnostics
     * @param detail brief sanitized explanation
     * @return a new {@link SkillException}
     */
    private static SkillException malformed(SkillId id, String detail) {
        return new SkillException(SkillError.MALFORMED, SkillValidation.safeDiagnostic(SkillError.MALFORMED, id, detail));
    }

    /**
     * Constructs a sanitized {@link SkillError#LIMIT} exception.
     *
     * @param id skill identity for safe diagnostics
     * @param detail brief sanitized explanation
     * @return a new {@link SkillException}
     */
    private static SkillException limit(SkillId id, String detail) {
        return new SkillException(SkillError.LIMIT, SkillValidation.safeDiagnostic(SkillError.LIMIT, id, detail));
    }
}
