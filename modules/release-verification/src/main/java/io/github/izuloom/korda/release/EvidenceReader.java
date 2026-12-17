package io.github.izuloom.korda.release;

import io.github.izuloom.korda.release.internal.report.JUnitXmlReader;
import io.github.izuloom.korda.release.internal.report.JmhReader;
import io.github.izuloom.korda.release.internal.report.V1Codec;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

/**
 * Reader converting one bounded immutable external report file into a verified {@link Evidence}
 * observation bound to host-supplied process facts.
 *
 * <p>The built-in factories return immutable, thread-safe readers for the v1 schemas
 * {@code junit-xml/1}, {@code jmh-json/1}, and {@code korda-release/1}, performing eager control
 * input validation and deferring all file access until {@link #read(Path, Identity, String, String)}.
 * Unknown, corrupt, or incomplete input raises {@link IOException}; negative oracles return
 * failing or incomplete {@link Evidence}.
 */
@FunctionalInterface
public interface EvidenceReader {

    /**
     * Creates an immutable, thread-safe reader for {@code junit-xml/1} reports bound to
     * {@code facts} and an exact nonempty set of expected leaf identifiers.
     *
     * <p>Each leaf identifier is a compact JSON array of nonempty strings containing outermost to
     * innermost suite names followed by {@code classname} and {@code name}. No file access occurs
     * during construction.
     *
     * @param facts host-authenticated process facts bound to the assignment
     * @param leafIds nonempty set of expected compact-JSON leaf identifiers (copied defensively)
     * @return immutable {@code junit-xml/1} evidence reader
     * @throws NullPointerException if {@code facts}, {@code leafIds}, or any element is null
     * @throws IllegalArgumentException if {@code leafIds} is empty or contains malformed leaf IDs
     */
    static EvidenceReader junitXml(ReportFacts facts, Set<String> leafIds) {
        return JUnitXmlReader.create(facts, leafIds);
    }

    /**
     * Creates an immutable, thread-safe reader for {@code jmh-json/1} benchmark reports bound to
     * {@code facts} and an exact benchmark, parameter map, mode, unit, decimal threshold, and
     * comparison direction.
     *
     * <p>No unit conversion is performed and no file access occurs during construction.
     *
     * @param facts host-authenticated process facts bound to the assignment
     * @param benchmark nonempty exact JMH benchmark name
     * @param params complete exact parameter map (empty map matches absent or empty params; copied
     *     defensively)
     * @param mode nonempty exact JMH benchmark mode (for example {@code avgt})
     * @param unit nonempty exact {@code primaryMetric.scoreUnit} token (for example {@code ms/op})
     * @param threshold finite decimal score threshold compared via {@link BigDecimal#compareTo}
     * @param direction whether lower or higher scores satisfy the threshold
     * @return immutable {@code jmh-json/1} evidence reader
     * @throws NullPointerException if any argument or parameter map entry is null
     * @throws IllegalArgumentException if any string control input is blank or invalid
     */
    static EvidenceReader jmh(
            ReportFacts facts,
            String benchmark,
            Map<String, String> params,
            String mode,
            String unit,
            BigDecimal threshold,
            Direction direction) {
        return JmhReader.create(facts, benchmark, params, mode, unit, threshold, direction);
    }

    /**
     * Creates an immutable, thread-safe reader for {@code korda-release/1} authoritative JSON
     * reports bound to {@code facts}.
     *
     * <p>Recomputes the outer decision's canonical {@code evidenceDigest} over the full report
     * array before selecting the matching record and preserves the record's original inner trace
     * digest separately from {@link ReportFacts#rawSha256()}.
     *
     * @param facts host-authenticated process facts bound to the assignment
     * @return immutable {@code korda-release/1} evidence reader
     * @throws NullPointerException if {@code facts} is null
     */
    static EvidenceReader korda(ReportFacts facts) {
        return V1Codec.kordaReader(facts);
    }

    /**
     * Reads one regular report file without following symbolic links, bounds allocations, verifies
     * schema, raw file digest, and expected identity, closes all handles, and returns the resulting
     * {@link Evidence}.
     *
     * @param file regular report file path to read once
     * @param expected expected protected job identity
     * @param producer expected producer identifier matching REL-1.1 syntax
     * @param schema exact report schema token (v1 tokens: {@code junit-xml/1}, {@code jmh-json/1},
     *     {@code korda-release/1})
     * @return verified {@link Evidence} observation
     * @throws NullPointerException if any argument is null
     * @throws IllegalArgumentException if {@code producer} is malformed
     * @throws IOException if the file is missing, unreadable, symbolic, oversized, hash-mismatched,
     *     uses an unsupported schema, or contains malformed or incomplete syntax
     */
    Evidence read(Path file, Identity expected, String producer, String schema) throws IOException;
}
