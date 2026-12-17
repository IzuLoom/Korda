package io.github.izuloom.korda.release.internal.report;

import io.github.izuloom.korda.release.Decision;
import io.github.izuloom.korda.release.Evidence;
import io.github.izuloom.korda.release.Finding;
import io.github.izuloom.korda.release.ReportWriter;
import io.github.izuloom.korda.release.Verdict;
import io.github.izuloom.korda.release.internal.Validation;
import io.github.izuloom.korda.release.internal.integrity.CanonicalDigest;
import io.github.izuloom.korda.release.internal.integrity.SecureFiles;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/**
 * Stateless {@link ReportWriter} implementation emitting canonical v1 JSON, escaped JUnit XML, and
 * bounded redacted UTF-8 summaries through create-only atomic promotion.
 */
public final class Writers implements ReportWriter {

    private static final Writers INSTANCE = new Writers();
    private static final int MAX_SUMMARY_BYTES = 1024 * 1024;

    /** Creates the singleton stateless writer. */
    private Writers() {}

    /**
     * Returns the stateless standard {@link ReportWriter}.
     *
     * @return standard writer instance
     */
    public static ReportWriter standard() {
        return INSTANCE;
    }

    /** {@inheritDoc} */
    @Override
    public void writeJson(Path output, Decision result, List<Evidence> records) throws IOException {
        Objects.requireNonNull(output, "output");
        List<Evidence> sorted = verifyEvidenceDigest(result, records);
        String json = CanonicalDigest.canonicalV1ReportJson(result, sorted);
        SecureFiles.writeAtomicallyCreateNew(output, json.getBytes(StandardCharsets.UTF_8));
    }

    /** {@inheritDoc} */
    @Override
    public void writeJUnitXml(Path output, Decision result, List<Evidence> records) throws IOException {
        Objects.requireNonNull(output, "output");
        List<Evidence> sorted = verifyEvidenceDigest(result, records);

        boolean blocked = result.verdict() != Verdict.PASS;
        int totalCases = sorted.size() + (blocked ? 1 : 0);
        int failures = 0;
        int skipped = 0;
        for (Evidence ev : sorted) {
            if (ev.verdict() == Verdict.FAIL) {
                failures++;
            } else if (ev.verdict() == Verdict.INCOMPLETE) {
                skipped++;
            }
        }
        if (blocked) {
            failures++;
        }

        StringBuilder xml = new StringBuilder(1024);
        xml.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        xml.append("<testsuite name=\"korda.release.gate\" tests=\"").append(totalCases)
                .append("\" failures=\"").append(failures)
                .append("\" errors=\"0\" skipped=\"").append(skipped).append("\">\n");

        for (Evidence ev : sorted) {
            String className = "korda.release." + ev.producer() + "." + ev.key().target();
            String caseName = ev.key().id() + "#" + ev.identity().job() + "@" + ev.identity().attempt();
            xml.append("  <testcase classname=\"");
            appendXmlEscaped(xml, className);
            xml.append("\" name=\"");
            appendXmlEscaped(xml, caseName);
            xml.append("\">");
            if (ev.verdict() == Verdict.FAIL) {
                xml.append("\n    <failure type=\"FAIL\" message=\"");
                appendXmlEscaped(xml, summarizeFindings(ev.findings(), "FAIL"));
                xml.append("\"/>\n  ");
            } else if (ev.verdict() == Verdict.INCOMPLETE) {
                xml.append("\n    <skipped message=\"");
                appendXmlEscaped(xml, summarizeFindings(ev.findings(), "INCOMPLETE"));
                xml.append("\"/>\n  ");
            }
            xml.append("</testcase>\n");
        }

        if (blocked) {
            xml.append("  <testcase classname=\"io.github.izuloom.korda.release.ReleaseGate\" name=\"gate\">\n");
            xml.append("    <failure type=\"");
            appendXmlEscaped(xml, result.verdict().name());
            xml.append("\" message=\"");
            appendXmlEscaped(xml, summarizeFindings(result.findings(), result.verdict().name()));
            xml.append("\"/>\n");
            xml.append("  </testcase>\n");
        }

        xml.append("</testsuite>\n");
        SecureFiles.writeAtomicallyCreateNew(output, xml.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** {@inheritDoc} */
    @Override
    public void writeSummary(Path output, Decision result, List<Evidence> records) throws IOException {
        Objects.requireNonNull(output, "output");
        List<Evidence> sorted = verifyEvidenceDigest(result, records);

        StringBuilder sb = new StringBuilder(1024);
        sb.append("Release Gate Verdict: ").append(result.verdict().name()).append('\n');
        sb.append("Evidence Digest: ").append(result.evidenceDigest()).append('\n');
        sb.append("Records: ").append(sorted.size()).append('\n');
        sb.append("Findings: ").append(result.findings().size()).append('\n');

        for (Evidence ev : sorted) {
            sb.append("- key=").append(ev.key().id())
                    .append(" target=").append(ev.key().target())
                    .append(" producer=").append(ev.producer())
                    .append(" job=").append(ev.identity().job())
                    .append(" attempt=").append(ev.identity().attempt())
                    .append(" verdict=").append(ev.verdict().name())
                    .append(" exit=").append(ev.exit())
                    .append(" scheduled=").append(ev.counts().scheduled())
                    .append(" started=").append(ev.counts().started())
                    .append(" succeeded=").append(ev.counts().succeeded())
                    .append(" failed=").append(ev.counts().failed())
                    .append(" cancelled=").append(ev.counts().cancelled())
                    .append(" skipped=").append(ev.counts().skipped())
                    .append('\n');
            for (Finding f : ev.findings()) {
                if (f.index().isPresent()) {
                    sb.append("  replay-selector: id=").append(ev.key().id())
                            .append(" target=").append(ev.key().target())
                            .append(" index=").append(f.index().getAsLong())
                            .append(" code=").append(f.code())
                            .append('\n');
                }
            }
            if (sb.length() > MAX_SUMMARY_BYTES / 2) {
                break;
            }
        }

        for (Finding f : result.findings()) {
            sb.append("finding: code=").append(f.code())
                    .append(" expected=").append(Validation.sanitizeTokenText(f.expected()))
                    .append(" actual=").append(Validation.sanitizeTokenText(f.actual()));
            if (f.index().isPresent()) {
                sb.append(" index=").append(f.index().getAsLong());
            }
            sb.append('\n');
            if (sb.length() > MAX_SUMMARY_BYTES - 512) {
                sb.append("... truncated summary output ...\n");
                break;
            }
        }

        SecureFiles.writeAtomicallyCreateNew(output, sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Validates non-null inputs, sorts {@code records} canonically, and verifies that
     * {@link Decision#evidenceDigest()} matches the recomputed canonical evidence array digest.
     *
     * @param result gate decision
     * @param records evidence records
     * @return canonically sorted evidence list
     */
    private static List<Evidence> verifyEvidenceDigest(Decision result, List<Evidence> records) {
        Objects.requireNonNull(result, "result");
        Objects.requireNonNull(records, "records");
        List<Evidence> sorted = CanonicalDigest.sortEvidence(records);
        String computed = CanonicalDigest.evidenceArrayDigest(sorted);
        if (!computed.equals(result.evidenceDigest())) {
            throw new IllegalArgumentException(
                    "Decision evidenceDigest (" + result.evidenceDigest()
                            + ") does not match records digest (" + computed + ")");
        }
        return sorted;
    }

    /**
     * Builds a sanitized compact summary of finding codes for XML failure/skipped attributes.
     *
     * @param findings list of findings
     * @param fallback fallback label when findings list is empty
     * @return sanitized message
     */
    private static String summarizeFindings(List<Finding> findings, String fallback) {
        if (findings.isEmpty()) {
            return fallback;
        }
        StringBuilder sb = new StringBuilder();
        int limit = Math.min(findings.size(), 20);
        for (int i = 0; i < limit; i++) {
            if (i > 0) {
                sb.append("; ");
            }
            Finding f = findings.get(i);
            sb.append(f.code()).append('(')
                    .append(Validation.sanitizeTokenText(f.expected()))
                    .append(" != ")
                    .append(Validation.sanitizeTokenText(f.actual()));
            if (f.index().isPresent()) {
                sb.append(" @").append(f.index().getAsLong());
            }
            sb.append(')');
        }
        if (findings.size() > limit) {
            sb.append("; +").append(findings.size() - limit).append(" more");
        }
        return sb.toString();
    }

    /**
     * Escapes XML special characters and strips invalid XML 1.0 control characters.
     *
     * @param out target builder
     * @param text raw text
     */
    private static void appendXmlEscaped(StringBuilder out, String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\'' -> out.append("&apos;");
                default -> {
                    if (c == '\t' || c == '\n' || c == '\r' || (c >= 0x20 && c <= 0xD7FF) || (c >= 0xE000 && c <= 0xFFFD)) {
                        out.append(c);
                    }
                }
            }
        }
    }
}
