package io.github.izuloom.korda.release;

import io.github.izuloom.korda.release.internal.report.Writers;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/**
 * Atomic, create-only report writer emitting canonical v1 JSON, escaped JUnit XML, and bounded
 * UTF-8 diagnostic summaries from a verified {@link Decision} and its {@link Evidence} records.
 *
 * <p>Every write synchronously verifies {@link Decision#evidenceDigest()} against the canonical
 * ordered evidence array before writing to a private temporary sibling file and atomically
 * promoting to a fresh, absent destination path. Preexisting targets (including symbolic links)
 * or unavailable atomic promotion fail with {@link IOException} without modifying existing files.
 * Concurrent writes must target distinct files.
 */
public interface ReportWriter {

    /**
     * Returns a stateless, thread-safe standard {@link ReportWriter} implementation.
     *
     * @return stateless standard report writer
     */
    static ReportWriter standard() {
        return Writers.standard();
    }

    /**
     * Writes the canonical v1 JSON report ({@code schemaVersion=1, decision, records}) atomically
     * to a fresh destination file.
     *
     * @param output fresh, absent destination file path
     * @param result verified gate decision whose digest must match {@code records}
     * @param records evidence records corresponding to {@code result}
     * @throws NullPointerException if any argument or record element is null
     * @throws IllegalArgumentException if {@code result.evidenceDigest()} does not match
     *     {@code records}
     * @throws IOException if {@code output} already exists, contains symbolic links, or atomic
     *     durable promotion fails
     */
    void writeJson(Path output, Decision result, List<Evidence> records) throws IOException;

    /**
     * Writes an escaped JUnit XML report with one test case per observed cell and an explicit
     * failing gate test case on any blocked ({@link Verdict#FAIL} or {@link Verdict#INCOMPLETE})
     * result, atomically to a fresh destination file.
     *
     * @param output fresh, absent destination file path
     * @param result verified gate decision whose digest must match {@code records}
     * @param records evidence records corresponding to {@code result}
     * @throws NullPointerException if any argument or record element is null
     * @throws IllegalArgumentException if {@code result.evidenceDigest()} does not match
     *     {@code records}
     * @throws IOException if {@code output} already exists, contains symbolic links, or atomic
     *     durable promotion fails
     */
    void writeJUnitXml(Path output, Decision result, List<Evidence> records) throws IOException;

    /**
     * Writes a bounded UTF-8 diagnostic summary with per-scenario expectations, observations,
     * findings, and minimal replay selectors, atomically to a fresh destination file.
     *
     * @param output fresh, absent destination file path
     * @param result verified gate decision whose digest must match {@code records}
     * @param records evidence records corresponding to {@code result}
     * @throws NullPointerException if any argument or record element is null
     * @throws IllegalArgumentException if {@code result.evidenceDigest()} does not match
     *     {@code records}
     * @throws IOException if {@code output} already exists, contains symbolic links, or atomic
     *     durable promotion fails
     */
    void writeSummary(Path output, Decision result, List<Evidence> records) throws IOException;
}
