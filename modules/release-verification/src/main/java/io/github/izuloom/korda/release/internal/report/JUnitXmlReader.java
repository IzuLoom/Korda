package io.github.izuloom.korda.release.internal.report;

import io.github.izuloom.korda.release.Counts;
import io.github.izuloom.korda.release.Evidence;
import io.github.izuloom.korda.release.EvidenceReader;
import io.github.izuloom.korda.release.Finding;
import io.github.izuloom.korda.release.Identity;
import io.github.izuloom.korda.release.ReportFacts;
import io.github.izuloom.korda.release.Verdict;
import io.github.izuloom.korda.release.internal.Validation;
import io.github.izuloom.korda.release.internal.integrity.CanonicalDigest;
import io.github.izuloom.korda.release.internal.integrity.SecureFiles;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;

/**
 * Hardened StAX streaming {@code junit-xml/1} {@link EvidenceReader}.
 *
 * <p>Disables DTDs and external entities completely, enforces a maximum element depth of 64 and
 * maximum scalar length of 64 KiB, validates per-suite aggregate counts against descendant leaves
 * without double-counting nested suites, enforces exact expected leaf ID matching, and applies
 * failure precedence over forged zero summary attributes.
 */
public final class JUnitXmlReader {

    /** Supported v1 JUnit XML report schema token. */
    public static final String JUNIT_XML_SCHEMA_V1 = "junit-xml/1";

    /** Prevents instantiation of this stateless reader factory. */
    private JUnitXmlReader() {}

    /**
     * Validates control inputs and returns an immutable, thread-safe {@code junit-xml/1} reader.
     *
     * @param facts host-authenticated process facts
     * @param leafIds nonempty set of expected compact JSON array leaf IDs
     * @return immutable {@link EvidenceReader}
     */
    public static EvidenceReader create(ReportFacts facts, Set<String> leafIds) {
        Objects.requireNonNull(facts, "facts");
        Objects.requireNonNull(leafIds, "leafIds");
        Set<String> validated = new HashSet<>(leafIds.size());
        for (String id : leafIds) {
            Objects.requireNonNull(id, "leafId");
            validateLeafId(id);
            validated.add(id);
        }
        if (validated.isEmpty()) {
            throw new IllegalArgumentException("leafIds must not be empty");
        }
        Set<String> expectedLeaves = Set.copyOf(validated);
        return (Path file, Identity expected, String producer, String schema) ->
                readFile(facts, expectedLeaves, file, expected, producer, schema);
    }

    /**
     * Validates that {@code leafId} is a canonical compact JSON array of at least three nonempty
     * strings ({@code [suite..., classname, name]}).
     *
     * @param leafId candidate leaf identifier
     */
    private static void validateLeafId(String leafId) {
        try (JsonParser p = StrictJson.openParser(leafId.getBytes(StandardCharsets.UTF_8))) {
            if (StrictJson.nextToken(p) != JsonToken.START_ARRAY) {
                throw new IllegalArgumentException("Leaf ID must be a JSON array: " + leafId);
            }
            List<String> parts = new ArrayList<>();
            while (StrictJson.nextToken(p) != JsonToken.END_ARRAY) {
                String s = StrictJson.readString(p, "leafId segment");
                if (s.isEmpty()) {
                    throw new IllegalArgumentException("Leaf ID segment must be nonempty");
                }
                parts.add(s);
            }
            StrictJson.expectEndOfInput(p);
            if (parts.size() < 3) {
                throw new IllegalArgumentException("Leaf ID must have at least suite, classname, and name");
            }
            String canonical = CanonicalDigest.canonicalStringArray(parts);
            if (!canonical.equals(leafId)) {
                throw new IllegalArgumentException("Leaf ID must be canonical compact JSON: " + leafId);
            }
        } catch (IOException ex) {
            throw new IllegalArgumentException("Invalid leaf ID syntax: " + leafId, ex);
        }
    }

    /**
     * Reads, hashes, parses, and validates one JUnit XML report against {@code facts} and
     * {@code expectedLeaves}.
     *
     * @param facts host process facts
     * @param expectedLeaves exact expected leaf ID set
     * @param file regular XML report file
     * @param expected expected job identity
     * @param producer expected producer identifier
     * @param schema expected schema token ({@code junit-xml/1})
     * @return verified {@link Evidence}
     * @throws IOException on unreadable, oversized, hash-mismatched, or invalid XML input
     */
    private static Evidence readFile(
            ReportFacts facts,
            Set<String> expectedLeaves,
            Path file,
            Identity expected,
            String producer,
            String schema)
            throws IOException {
        Objects.requireNonNull(file, "file");
        Objects.requireNonNull(expected, "expected");
        Validation.requireIdentifier(producer, "producer");
        Objects.requireNonNull(schema, "schema");
        if (!JUNIT_XML_SCHEMA_V1.equals(schema)) {
            throw new IOException("INVALID_REPORT: unsupported schema '" + schema + "', expected " + JUNIT_XML_SCHEMA_V1);
        }

        SecureFiles.HashedBytes hashed = SecureFiles.readAndHashRegularFile(file, SecureFiles.MAX_REPORT_BYTES);
        if (!hashed.sha256().equals(facts.rawSha256())) {
            throw new IOException("PAYLOAD_CHANGED: raw XML SHA-256 mismatch: expected "
                    + facts.rawSha256() + " actual " + hashed.sha256());
        }
        if (hashed.size() == 0L) {
            throw new IOException("INVALID_REPORT: empty XML document");
        }

        ParsedXml parsed = parseXml(hashed.bytes());
        long activeNanos = Validation.toNanosChecked(
                Duration.between(facts.start(), facts.end()), "process elapsed");

        List<Finding> findings = new ArrayList<>();
        boolean anyFailure = false;
        boolean anyIncomplete = false;

        // Check for unexpected extra testcases.
        for (String observed : parsed.leafOutcomes.keySet()) {
            if (!expectedLeaves.contains(observed)) {
                throw new IOException("INVALID_REPORT: unexpected JUnit testcase leaf: " + observed);
            }
        }

        // Evaluate expected leaves in deterministic order.
        List<String> sortedExpected = new ArrayList<>(expectedLeaves);
        sortedExpected.sort(Validation::compareUtf8);
        for (String leaf : sortedExpected) {
            LeafOutcome outcome = parsed.leafOutcomes.get(leaf);
            if (outcome == null) {
                anyIncomplete = true;
                addBounded(findings, new Finding("NOT_EXECUTED", leaf, "missing", OptionalLong.empty()));
            } else if (outcome == LeafOutcome.FAILED || outcome == LeafOutcome.ERROR) {
                anyFailure = true;
                addBounded(findings, new Finding("ASSERTION", leaf + ":pass", outcome.name(), OptionalLong.empty()));
            } else if (outcome == LeafOutcome.SKIPPED) {
                anyIncomplete = true;
                addBounded(findings, new Finding("NOT_EXECUTED", leaf + ":pass", "SKIPPED", OptionalLong.empty()));
            }
        }

        // Check host process exit status.
        if (facts.exit() != 0) {
            anyFailure = true;
            addBounded(findings, new Finding("PROCESS_EXIT", "exit=0", "exit=" + facts.exit(), OptionalLong.empty()));
        }

        // Per Rehearsal Decisions: explicit failure/error has precedence over forged zero aggregate.
        // Otherwise, any suite aggregate mismatch invalidates the report.
        if (!anyFailure && parsed.aggregateMismatch != null) {
            throw new IOException("INVALID_REPORT: JUnit suite aggregate mismatch: " + parsed.aggregateMismatch);
        }

        Verdict verdict;
        Counts counts;
        if (anyFailure) {
            verdict = Verdict.FAIL;
            counts = new Counts(1L, 1L, 0L, 1L, 0L, 0L, 0L, 0L, activeNanos, List.of());
        } else if (anyIncomplete) {
            verdict = Verdict.INCOMPLETE;
            counts = new Counts(1L, 0L, 0L, 0L, 0L, 1L, 0L, 0L, activeNanos, List.of());
        } else {
            verdict = Verdict.PASS;
            counts = new Counts(1L, 1L, 1L, 0L, 0L, 0L, 0L, 0L, activeNanos, List.of());
        }

        return new Evidence(
                expected,
                facts.key(),
                producer,
                facts.toolVersion(),
                facts.start(),
                facts.end(),
                facts.exit(),
                verdict,
                counts,
                facts.rawSha256(),
                facts.environmentDigest(),
                facts.cleanupRef(),
                findings);
    }

    /**
     * Parses JUnit XML bytes with a hardened StAX reader that disables DTDs and external entities.
     *
     * @param xmlBytes raw XML bytes
     * @return parsed testcase outcomes and aggregate check state
     * @throws IOException on XML error, DTD/entity encounter, depth/scalar overflow, or malformed
     *     structure
     */
    private static ParsedXml parseXml(byte[] xmlBytes) throws IOException {
        XMLInputFactory factory = XMLInputFactory.newDefaultFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, Boolean.FALSE);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, Boolean.FALSE);
        factory.setProperty(XMLInputFactory.IS_REPLACING_ENTITY_REFERENCES, Boolean.FALSE);
        factory.setXMLResolver((publicId, systemId, baseUri, namespace) -> {
            throw new XMLStreamException("External XML entity resolution is forbidden");
        });

        Map<String, LeafOutcome> outcomes = new HashMap<>();
        Deque<SuiteFrame> suiteStack = new ArrayDeque<>();
        int depth = 0;
        boolean sawRoot = false;
        String currentLeafId = null;
        LeafOutcome currentOutcome = null;
        int currentTextBytes = 0;
        String aggregateMismatch = null;

        try {
            XMLStreamReader r = factory.createXMLStreamReader(new ByteArrayInputStream(xmlBytes), "UTF-8");
            try {
                while (r.hasNext()) {
                    int event = r.next();
                    switch (event) {
                        case XMLStreamConstants.DTD, XMLStreamConstants.ENTITY_REFERENCE ->
                                throw new IOException("INVALID_REPORT: DTD and entity references are forbidden in XML");
                        case XMLStreamConstants.START_ELEMENT -> {
                            depth++;
                            if (depth > Validation.MAX_PATH_DEPTH) {
                                throw new IOException("INVALID_REPORT: XML element depth exceeds 64");
                            }
                            currentTextBytes = 0;
                            String tag = r.getLocalName();
                            validateAttributes(r);
                            if (!sawRoot) {
                                sawRoot = true;
                                if (!"testsuite".equals(tag) && !"testsuites".equals(tag)) {
                                    throw new IOException("INVALID_REPORT: unsupported XML root element: " + tag);
                                }
                            }
                            if ("testsuite".equals(tag)) {
                                String suiteName = r.getAttributeValue(null, "name");
                                if (suiteName == null || suiteName.isEmpty()) {
                                    throw new IOException("INVALID_REPORT: testsuite missing nonempty name");
                                }
                                SuiteFrame frame = new SuiteFrame(
                                        suiteName,
                                        parseOptionalCount(r, "tests"),
                                        parseOptionalCount(r, "failures"),
                                        parseOptionalCount(r, "errors"),
                                        parseOptionalCount(r, "skipped"));
                                suiteStack.push(frame);
                            } else if ("testcase".equals(tag)) {
                                if (suiteStack.isEmpty()) {
                                    throw new IOException("INVALID_REPORT: testcase outside testsuite");
                                }
                                if (currentLeafId != null) {
                                    throw new IOException("INVALID_REPORT: nested testcase element");
                                }
                                String classname = r.getAttributeValue(null, "classname");
                                String name = r.getAttributeValue(null, "name");
                                if (classname == null || classname.isEmpty() || name == null || name.isEmpty()) {
                                    throw new IOException("INVALID_REPORT: testcase missing classname or name");
                                }
                                List<String> parts = new ArrayList<>(suiteStack.size() + 2);
                                // Iterate suiteStack from outermost to innermost.
                                List<SuiteFrame> reversed = new ArrayList<>(suiteStack);
                                for (int i = reversed.size() - 1; i >= 0; i--) {
                                    parts.add(reversed.get(i).name);
                                }
                                parts.add(classname);
                                parts.add(name);
                                currentLeafId = CanonicalDigest.canonicalStringArray(parts);
                                currentOutcome = LeafOutcome.PASSED;
                            } else if (currentLeafId != null) {
                                if ("failure".equals(tag)) {
                                    currentOutcome = mergeOutcome(currentOutcome, LeafOutcome.FAILED);
                                } else if ("error".equals(tag)) {
                                    currentOutcome = mergeOutcome(currentOutcome, LeafOutcome.ERROR);
                                } else if ("skipped".equals(tag)) {
                                    currentOutcome = mergeOutcome(currentOutcome, LeafOutcome.SKIPPED);
                                }
                            }
                        }
                        case XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA -> {
                            String text = r.getText();
                            if (text != null) {
                                currentTextBytes += text.getBytes(StandardCharsets.UTF_8).length;
                                if (currentTextBytes > Validation.MAX_SCALAR_BYTES) {
                                    throw new IOException("INVALID_REPORT: XML text scalar exceeds 64 KiB");
                                }
                            }
                        }
                        case XMLStreamConstants.END_ELEMENT -> {
                            String tag = r.getLocalName();
                            if ("testcase".equals(tag) && currentLeafId != null) {
                                if (outcomes.put(currentLeafId, currentOutcome) != null) {
                                    throw new IOException("INVALID_REPORT: duplicate testcase leaf ID: " + currentLeafId);
                                }
                                // Credit every enclosing suite with this single leaf without double-counting.
                                for (SuiteFrame sf : suiteStack) {
                                    sf.leafTests++;
                                    switch (currentOutcome) {
                                        case FAILED -> sf.leafFailures++;
                                        case ERROR -> sf.leafErrors++;
                                        case SKIPPED -> sf.leafSkipped++;
                                        case PASSED -> {
                                            // Pass leaf counted only in leafTests.
                                        }
                                    }
                                }
                                currentLeafId = null;
                                currentOutcome = null;
                            } else if ("testsuite".equals(tag) && !suiteStack.isEmpty()) {
                                SuiteFrame finished = suiteStack.pop();
                                String mismatch = finished.checkAggregates();
                                if (mismatch != null && aggregateMismatch == null) {
                                    aggregateMismatch = mismatch;
                                }
                            }
                            depth--;
                            currentTextBytes = 0;
                        }
                        default -> {
                            // Ignore comments, whitespace, processing instructions, document markers.
                        }
                    }
                }
            } finally {
                r.close();
            }
        } catch (XMLStreamException ex) {
            throw new IOException("INVALID_REPORT: malformed JUnit XML: " + ex.getMessage(), ex);
        }

        if (!sawRoot) {
            throw new IOException("INVALID_REPORT: XML document contained no root element");
        }
        return new ParsedXml(outcomes, aggregateMismatch);
    }

    /**
     * Validates all attribute values on the current XML start element against the 64 KiB scalar
     * bound and Unicode validity rules.
     *
     * @param r active StAX reader
     * @throws IOException if any attribute exceeds 64 KiB UTF-8 or contains invalid Unicode
     */
    private static void validateAttributes(XMLStreamReader r) throws IOException {
        int count = r.getAttributeCount();
        for (int i = 0; i < count; i++) {
            String val = r.getAttributeValue(i);
            if (val != null) {
                try {
                    Validation.requireBoundedUnicode(val, "xml attribute");
                } catch (IllegalArgumentException ex) {
                    throw new IOException("INVALID_REPORT: " + ex.getMessage(), ex);
                }
            }
        }
    }

    /**
     * Parses an optional nonnegative integer attribute on a {@code <testsuite>} element.
     *
     * @param r active StAX reader
     * @param attr attribute name
     * @return parsed nonnegative integer or null if attribute is absent
     * @throws IOException if the attribute is malformed or negative
     */
    private static Integer parseOptionalCount(XMLStreamReader r, String attr) throws IOException {
        String raw = r.getAttributeValue(null, attr);
        if (raw == null) {
            return null;
        }
        try {
            int val = Integer.parseInt(raw.trim());
            if (val < 0) {
                throw new IOException("Negative JUnit attribute " + attr + "=" + raw);
            }
            return val;
        } catch (NumberFormatException ex) {
            throw new IOException("Malformed JUnit attribute " + attr + "=" + raw, ex);
        }
    }

    /**
     * Combines testcase child outcomes, rejecting conflicting skipped + failure combinations.
     *
     * @param current existing outcome on this testcase
     * @param next newly encountered child outcome
     * @return merged outcome
     * @throws IOException if skipped conflicts with failure/error
     */
    private static LeafOutcome mergeOutcome(LeafOutcome current, LeafOutcome next) throws IOException {
        if (current == LeafOutcome.PASSED) {
            return next;
        }
        if ((current == LeafOutcome.SKIPPED && (next == LeafOutcome.FAILED || next == LeafOutcome.ERROR))
                || (next == LeafOutcome.SKIPPED && (current == LeafOutcome.FAILED || current == LeafOutcome.ERROR))) {
            throw new IOException("INVALID_REPORT: conflicting testcase outcomes " + current + " and " + next);
        }
        return current == LeafOutcome.ERROR ? current : next;
    }

    /**
     * Appends a finding if the per-evidence cap of 100 entries has not been reached.
     *
     * @param findings finding list
     * @param finding finding to add
     */
    private static void addBounded(List<Finding> findings, Finding finding) {
        if (findings.size() < Validation.MAX_EVIDENCE_FINDINGS) {
            findings.add(finding);
        }
    }

    /** Individual testcase outcome classification. */
    private enum LeafOutcome {
        /** Testcase passed with no failure, error, or skipped element. */
        PASSED,
        /** Testcase contained a {@code <failure>} element. */
        FAILED,
        /** Testcase contained an {@code <error>} element. */
        ERROR,
        /** Testcase contained a {@code <skipped>} element. */
        SKIPPED
    }

    /** Aggregate counters tracked for one active {@code <testsuite>} element. */
    private static final class SuiteFrame {
        final String name;
        final Integer declaredTests;
        final Integer declaredFailures;
        final Integer declaredErrors;
        final Integer declaredSkipped;
        int leafTests;
        int leafFailures;
        int leafErrors;
        int leafSkipped;

        /**
         * Creates a suite tracking frame.
         *
         * @param name suite name
         * @param declaredTests optional declared tests attribute
         * @param declaredFailures optional declared failures attribute
         * @param declaredErrors optional declared errors attribute
         * @param declaredSkipped optional declared skipped attribute
         */
        SuiteFrame(
                String name,
                Integer declaredTests,
                Integer declaredFailures,
                Integer declaredErrors,
                Integer declaredSkipped) {
            this.name = name;
            this.declaredTests = declaredTests;
            this.declaredFailures = declaredFailures;
            this.declaredErrors = declaredErrors;
            this.declaredSkipped = declaredSkipped;
        }

        /**
         * Compares declared suite attributes against actual descendant leaf counts.
         *
         * @return mismatch description or null if all declared aggregates match
         */
        String checkAggregates() {
            if (declaredTests != null && declaredTests != leafTests) {
                return name + " tests declared=" + declaredTests + " observed=" + leafTests;
            }
            if (declaredFailures != null && declaredFailures != leafFailures) {
                return name + " failures declared=" + declaredFailures + " observed=" + leafFailures;
            }
            if (declaredErrors != null && declaredErrors != leafErrors) {
                return name + " errors declared=" + declaredErrors + " observed=" + leafErrors;
            }
            if (declaredSkipped != null && declaredSkipped != leafSkipped) {
                return name + " skipped declared=" + declaredSkipped + " observed=" + leafSkipped;
            }
            return null;
        }
    }

    /** Internal parsed XML summary. */
    private record ParsedXml(Map<String, LeafOutcome> leafOutcomes, String aggregateMismatch) {}
}
