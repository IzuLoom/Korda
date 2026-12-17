package io.github.izuloom.korda.release.internal.gate;

import io.github.izuloom.korda.release.Evidence;
import io.github.izuloom.korda.release.Finding;
import io.github.izuloom.korda.release.Identity;
import io.github.izuloom.korda.release.ScenarioKey;
import io.github.izuloom.korda.release.internal.Validation;
import io.github.izuloom.korda.release.internal.integrity.CanonicalDigest;
import java.util.Comparator;
import java.util.Map;
import java.util.Objects;

/**
 * Trusted assignment verification, cell coordinate modeling, and deterministic finding ordering
 * for release gate matrices.
 */
public final class Matrix {

    /** Prevents instantiation of this stateless matrix utility. */
    private Matrix() {}

    /**
     * One required {@code (ScenarioKey, producer)} cell in a homogeneous verification matrix.
     *
     * @param key required scenario key
     * @param producer required producer identifier
     */
    public record Cell(ScenarioKey key, String producer) implements Comparable<Cell> {

        /**
         * Validates non-null cell components.
         *
         * @param key scenario key
         * @param producer producer identifier
         */
        public Cell {
            Objects.requireNonNull(key, "key");
            Validation.requireIdentifier(producer, "producer");
        }

        /**
         * Orders cells canonically by scenario {@code id}, {@code target}, then {@code producer} in
         * unsigned UTF-8 byte order.
         *
         * @param other other cell
         * @return comparison result
         */
        @Override
        public int compareTo(Cell other) {
            int cmp = Validation.compareScenarioKey(this.key, other.key);
            return cmp != 0 ? cmp : Validation.compareUtf8(this.producer, other.producer);
        }

        /**
         * Returns a stable compact label for discrepancy reporting.
         *
         * @return compact cell descriptor
         */
        public String label() {
            return key.id() + "@" + key.target() + ":" + producer;
        }
    }

    /**
     * Tagged finding associating an optional {@link Cell} scope with a {@link Finding} so global
     * findings sort before cell findings and cell findings sort canonically per REL-1.3.
     *
     * @param cell owning cell, or {@code null} for global findings
     * @param finding discrepancy finding
     */
    public record ScopedFinding(Cell cell, Finding finding) {
        /**
         * Validates non-null finding.
         *
         * @param cell optional cell
         * @param finding non-null finding
         */
        public ScopedFinding {
            Objects.requireNonNull(finding, "finding");
        }
    }

    /**
     * Returns the deterministic comparator for {@link ScopedFinding}: global findings first, then
     * cell order by {@code (key.id, key.target, producer)}, then ASCII reason {@code code}, then
     * ascending {@code index} (absent first), then canonical JSON bytes of the finding.
     *
     * @return scoped finding comparator
     */
    public static Comparator<ScopedFinding> scopedFindingComparator() {
        return (a, b) -> {
            if (a.cell == null && b.cell != null) {
                return -1;
            }
            if (a.cell != null && b.cell == null) {
                return 1;
            }
            if (a.cell != null) {
                int cellCmp = a.cell.compareTo(b.cell);
                if (cellCmp != 0) {
                    return cellCmp;
                }
            }
            return compareFindings(a.finding, b.finding);
        };
    }

    /**
     * Compares two findings by ASCII code, ascending optional index (absent first), and canonical
     * finding JSON bytes.
     *
     * @param a first finding
     * @param b second finding
     * @return comparison result
     */
    public static int compareFindings(Finding a, Finding b) {
        int cmp = Validation.compareUtf8(a.code(), b.code());
        if (cmp != 0) {
            return cmp;
        }
        boolean aPresent = a.index().isPresent();
        boolean bPresent = b.index().isPresent();
        if (!aPresent && bPresent) {
            return -1;
        }
        if (aPresent && !bPresent) {
            return 1;
        }
        if (aPresent) {
            cmp = Long.compare(a.index().getAsLong(), b.index().getAsLong());
            if (cmp != 0) {
                return cmp;
            }
        }
        return Validation.compareUtf8(
                CanonicalDigest.canonicalFindingJson(a), CanonicalDigest.canonicalFindingJson(b));
    }

    /**
     * Verifies that an authenticated {@link Evidence} row matches the exact host-assigned
     * {@link Identity} for its {@link Cell} (detecting swapped job assignments across authorized
     * identities per R36).
     *
     * @param assignments trusted map from {@link Cell} to exact authorized {@link Identity}
     * @param row observed evidence row
     * @return true if the cell is assigned and its identity matches the exact assigned identity
     */
    public static boolean matchesAssignment(Map<Cell, Identity> assignments, Evidence row) {
        Objects.requireNonNull(assignments, "assignments");
        Objects.requireNonNull(row, "row");
        Identity assigned = assignments.get(new Cell(row.key(), row.producer()));
        return assigned != null && assigned.equals(row.identity());
    }
}
