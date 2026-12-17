package io.github.izuloom.korda.release.internal.integrity;

import io.github.izuloom.korda.release.Bucket;
import io.github.izuloom.korda.release.CandidateSet;
import io.github.izuloom.korda.release.Counts;
import io.github.izuloom.korda.release.Decision;
import io.github.izuloom.korda.release.Evidence;
import io.github.izuloom.korda.release.FileEntry;
import io.github.izuloom.korda.release.Finding;
import io.github.izuloom.korda.release.Identity;
import io.github.izuloom.korda.release.Policy;
import io.github.izuloom.korda.release.ReleasePlan;
import io.github.izuloom.korda.release.Resolved;
import io.github.izuloom.korda.release.ScenarioKey;
import io.github.izuloom.korda.release.Settings;
import io.github.izuloom.korda.release.internal.Validation;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Deterministic canonical UTF-8 JSON serializer and SHA-256 digest calculator implementing REL-1.3
 * canonical encoding rules (no BOM, no trailing newline, fixed declaration field order, unsigned
 * UTF-8 key and set sorting, lowercase hex digests, and strict scalar escaping).
 */
public final class CanonicalDigest {

    private static final HexFormat LOWER_HEX = HexFormat.of();

    /** Prevents instantiation of this stateless canonical digest utility. */
    private CanonicalDigest() {}

    /**
     * Creates a fresh SHA-256 {@link MessageDigest}.
     *
     * @return new SHA-256 digest instance
     */
    public static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }

    /**
     * Computes the lowercase 64-character hex SHA-256 digest of raw bytes.
     *
     * @param bytes raw input bytes
     * @return lowercase 64-hex SHA-256 string
     */
    public static String sha256Hex(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        return LOWER_HEX.formatHex(newSha256().digest(bytes));
    }

    /**
     * Computes the lowercase 64-character hex SHA-256 digest of a UTF-8 string.
     *
     * @param utf8 text encoded as UTF-8
     * @return lowercase 64-hex SHA-256 string
     */
    public static String sha256Hex(String utf8) {
        Objects.requireNonNull(utf8, "utf8");
        return sha256Hex(utf8.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Derives the deterministic signed 64-bit operation seed per REL-1.2 using the first 8 bytes of
     * SHA-256 over UTF-8 {@code id LF target LF signedDecimalSeed LF decimalIndex} as big-endian.
     *
     * @param key scenario key
     * @param rootSeed scenario root seed
     * @param index nonnegative logical operation index
     * @return deterministic signed 64-bit operation seed
     */
    public static long operationSeed(ScenarioKey key, long rootSeed, long index) {
        Objects.requireNonNull(key, "key");
        if (index < 0L) {
            throw new IllegalArgumentException("index must be nonnegative: " + index);
        }
        String payload = key.id() + "\n" + key.target() + "\n" + rootSeed + "\n" + index;
        byte[] digest = newSha256().digest(payload.getBytes(StandardCharsets.UTF_8));
        long result = 0L;
        for (int i = 0; i < 8; i++) {
            result = (result << 8) | (digest[i] & 0xFFL);
        }
        return result;
    }

    /**
     * Appends a JSON string literal escaped strictly per REL-1.3: escapes quotes and backslashes,
     * encodes control characters {@code 0x00..0x1F} as lowercase hex Unicode escapes, rejects unpaired
     * surrogates, and leaves all other Unicode scalar values intact.
     *
     * @param out target string builder
     * @param value string value to encode
     */
    public static void appendJsonString(StringBuilder out, String value) {
        Objects.requireNonNull(value, "value");
        out.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(i + 1))) {
                    throw new IllegalArgumentException("Unpaired high surrogate in canonical JSON string");
                }
                out.append(c).append(value.charAt(++i));
            } else if (Character.isLowSurrogate(c)) {
                throw new IllegalArgumentException("Unpaired low surrogate in canonical JSON string");
            } else if (c == '"') {
                out.append("\\\"");
            } else if (c == '\\') {
                out.append("\\\\");
            } else if (c < 0x20) {
                out.append("\\u00");
                out.append(Character.forDigit((c >>> 4) & 0xF, 16));
                out.append(Character.forDigit(c & 0xF, 16));
            } else {
                out.append(c);
            }
        }
        out.append('"');
    }

    /**
     * Serializes a list of strings as a compact canonical JSON array (used for JUnit XML leaf IDs).
     *
     * @param values ordered nonempty string list
     * @return compact canonical JSON array string
     */
    public static String canonicalStringArray(List<String> values) {
        StringBuilder sb = new StringBuilder();
        sb.append('[');
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            appendJsonString(sb, values.get(i));
        }
        sb.append(']');
        return sb.toString();
    }

    /**
     * Appends canonical JSON for a {@link ScenarioKey}.
     *
     * @param sb target builder
     * @param key scenario key
     */
    public static void appendScenarioKey(StringBuilder sb, ScenarioKey key) {
        sb.append("{\"id\":");
        appendJsonString(sb, key.id());
        sb.append(",\"target\":");
        appendJsonString(sb, key.target());
        sb.append('}');
    }

    /**
     * Computes the lowercase SHA-256 digest of a canonical {@link ScenarioKey}.
     *
     * @param key scenario key
     * @return lowercase 64-hex SHA-256 digest
     */
    public static String scenarioKeyDigest(ScenarioKey key) {
        StringBuilder sb = new StringBuilder();
        appendScenarioKey(sb, key);
        return sha256Hex(sb.toString());
    }

    /**
     * Appends canonical JSON for a {@link Settings} tuple, omitting absent optional fields and
     * sorting {@code resources} in unsigned UTF-8 byte order.
     *
     * @param sb target builder
     * @param settings settings value
     */
    public static void appendSettings(StringBuilder sb, Settings settings) {
        sb.append("{\"mode\":");
        appendJsonString(sb, settings.mode().name());
        sb.append(",\"level\":");
        appendJsonString(sb, settings.level().name());
        if (settings.iterations().isPresent()) {
            sb.append(",\"iterations\":").append(settings.iterations().getAsLong());
        }
        if (settings.duration().isPresent()) {
            sb.append(",\"duration\":");
            appendJsonString(sb, settings.duration().get().toString());
        }
        sb.append(",\"parallelism\":").append(settings.parallelism());
        if (settings.ratePerSecond().isPresent()) {
            sb.append(",\"ratePerSecond\":").append(settings.ratePerSecond().getAsInt());
        }
        sb.append(",\"tolerancePpm\":").append(settings.tolerancePpm());
        sb.append(",\"opTimeout\":");
        appendJsonString(sb, settings.opTimeout().toString());
        sb.append(",\"deadline\":");
        appendJsonString(sb, settings.deadline().toString());
        sb.append(",\"seed\":").append(settings.seed());
        sb.append(",\"resources\":[");
        List<String> res = new ArrayList<>(settings.resources());
        res.sort(Validation::compareUtf8);
        for (int i = 0; i < res.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            appendJsonString(sb, res.get(i));
        }
        sb.append("]}");
    }

    /**
     * Serializes the canonical protected policy payload (excluding {@code digest}) per REL-1.3.
     *
     * @param policy policy value
     * @return compact canonical UTF-8 JSON string
     */
    public static String canonicalPolicyJson(Policy policy) {
        Objects.requireNonNull(policy, "policy");
        StringBuilder sb = new StringBuilder();
        List<ScenarioKey> sortedKeys = new ArrayList<>(policy.required());
        sortedKeys.sort(Validation::compareScenarioKey);
        sb.append("{\"required\":[");
        for (int i = 0; i < sortedKeys.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            appendScenarioKey(sb, sortedKeys.get(i));
        }
        sb.append("],\"floors\":[");
        for (int i = 0; i < sortedKeys.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            ScenarioKey k = sortedKeys.get(i);
            sb.append("{\"key\":");
            appendScenarioKey(sb, k);
            sb.append(",\"value\":");
            appendSettings(sb, policy.floors().get(k));
            sb.append('}');
        }
        sb.append("],\"requiredProducers\":[");
        List<String> producers = new ArrayList<>(policy.requiredProducers());
        producers.sort(Validation::compareUtf8);
        for (int i = 0; i < producers.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            appendJsonString(sb, producers.get(i));
        }
        sb.append("],\"maxAge\":");
        appendJsonString(sb, policy.maxAge().toString());
        sb.append(",\"maxWorkers\":").append(policy.maxWorkers()).append('}');
        return sb.toString();
    }

    /**
     * Computes the canonical SHA-256 digest of a {@link Policy}'s five payload fields.
     *
     * @param policy policy value
     * @return lowercase 64-hex SHA-256 digest
     */
    public static String policyDigest(Policy policy) {
        return sha256Hex(canonicalPolicyJson(policy));
    }

    /**
     * Appends canonical JSON for a {@link Resolved} scenario entry, sorting {@code origins} keys
     * in unsigned UTF-8 byte order.
     *
     * @param sb target builder
     * @param resolved resolved scenario entry
     */
    public static void appendResolved(StringBuilder sb, Resolved resolved) {
        sb.append("{\"key\":");
        appendScenarioKey(sb, resolved.key());
        sb.append(",\"effective\":");
        appendSettings(sb, resolved.effective());
        sb.append(",\"origins\":{");
        List<String> keys = new ArrayList<>(resolved.origins().keySet());
        keys.sort(Validation::compareUtf8);
        for (int i = 0; i < keys.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            String k = keys.get(i);
            appendJsonString(sb, k);
            sb.append(':');
            appendJsonString(sb, resolved.origins().get(k));
        }
        sb.append("}}");
    }

    /**
     * Serializes the canonical plan payload (excluding {@code planDigest}) over sorted resolved
     * scenarios and {@code policyDigest}.
     *
     * @param scenarios sorted resolved scenarios
     * @param policyDigest protected policy digest
     * @return compact canonical UTF-8 JSON string
     */
    public static String canonicalPlanJson(List<Resolved> scenarios, String policyDigest) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"scenarios\":[");
        for (int i = 0; i < scenarios.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            appendResolved(sb, scenarios.get(i));
        }
        sb.append("],\"policyDigest\":");
        appendJsonString(sb, policyDigest);
        sb.append('}');
        return sb.toString();
    }

    /**
     * Computes the canonical SHA-256 plan digest over {@code scenarios} and {@code policyDigest}.
     *
     * @param scenarios sorted resolved scenarios
     * @param policyDigest protected policy digest
     * @return lowercase 64-hex SHA-256 digest
     */
    public static String planDigest(List<Resolved> scenarios, String policyDigest) {
        return sha256Hex(canonicalPlanJson(scenarios, policyDigest));
    }

    /**
     * Recomputes the canonical SHA-256 plan digest of an existing {@link ReleasePlan}.
     *
     * @param plan release plan
     * @return lowercase 64-hex SHA-256 digest
     */
    public static String planDigest(ReleasePlan plan) {
        return planDigest(plan.scenarios(), plan.policyDigest());
    }

    /**
     * Appends canonical JSON for a {@link FileEntry}.
     *
     * @param sb target builder
     * @param entry file entry
     */
    public static void appendFileEntry(StringBuilder sb, FileEntry entry) {
        sb.append("{\"path\":");
        appendJsonString(sb, entry.path());
        sb.append(",\"gav\":");
        appendJsonString(sb, entry.gav());
        sb.append(",\"classifier\":");
        appendJsonString(sb, entry.classifier());
        sb.append(",\"size\":").append(entry.size());
        sb.append(",\"sha256\":");
        appendJsonString(sb, entry.sha256());
        sb.append('}');
    }

    /**
     * Serializes the canonical candidate payload (excluding {@code digest}).
     *
     * @param releaseId release identifier
     * @param commit commit hash
     * @param sortedEntries path-sorted file entries
     * @return compact canonical UTF-8 JSON string
     */
    public static String canonicalCandidateJson(
            String releaseId, String commit, List<FileEntry> sortedEntries) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"releaseId\":");
        appendJsonString(sb, releaseId);
        sb.append(",\"commit\":");
        appendJsonString(sb, commit);
        sb.append(",\"entries\":[");
        for (int i = 0; i < sortedEntries.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            appendFileEntry(sb, sortedEntries.get(i));
        }
        sb.append("]}");
        return sb.toString();
    }

    /**
     * Computes the canonical candidate SHA-256 digest for release metadata and sorted entries.
     *
     * @param releaseId release identifier
     * @param commit commit hash
     * @param sortedEntries path-sorted file entries
     * @return lowercase 64-hex SHA-256 digest
     */
    public static String candidateDigest(
            String releaseId, String commit, List<FileEntry> sortedEntries) {
        return sha256Hex(canonicalCandidateJson(releaseId, commit, sortedEntries));
    }

    /**
     * Recomputes the canonical candidate SHA-256 digest for an existing {@link CandidateSet}.
     *
     * @param set candidate set
     * @return lowercase 64-hex SHA-256 digest
     */
    public static String candidateDigest(CandidateSet set) {
        return candidateDigest(set.releaseId(), set.commit(), set.entries());
    }

    /**
     * Appends canonical JSON for an {@link Identity}.
     *
     * @param sb target builder
     * @param id execution identity
     */
    public static void appendIdentity(StringBuilder sb, Identity id) {
        sb.append("{\"releaseId\":");
        appendJsonString(sb, id.releaseId());
        sb.append(",\"commit\":");
        appendJsonString(sb, id.commit());
        sb.append(",\"tag\":");
        appendJsonString(sb, id.tag());
        sb.append(",\"pipeline\":");
        appendJsonString(sb, id.pipeline());
        sb.append(",\"job\":");
        appendJsonString(sb, id.job());
        sb.append(",\"attempt\":").append(id.attempt());
        sb.append(",\"candidateDigest\":");
        appendJsonString(sb, id.candidateDigest());
        sb.append(",\"policyDigest\":");
        appendJsonString(sb, id.policyDigest());
        sb.append(",\"planDigest\":");
        appendJsonString(sb, id.planDigest());
        sb.append('}');
    }

    /**
     * Computes the canonical callback {@code cleanupRef} as the SHA-256 of the two-element JSON
     * array {@code [Identity, ScenarioKey]}.
     *
     * @param id execution identity
     * @param key scenario key
     * @return lowercase 64-hex SHA-256 cleanup correlation reference
     */
    public static String cleanupRef(Identity id, ScenarioKey key) {
        StringBuilder sb = new StringBuilder();
        sb.append('[');
        appendIdentity(sb, id);
        sb.append(',');
        appendScenarioKey(sb, key);
        sb.append(']');
        return sha256Hex(sb.toString());
    }

    /**
     * Appends canonical JSON for a {@link Bucket}.
     *
     * @param sb target builder
     * @param bucket pacing bucket
     */
    public static void appendBucket(StringBuilder sb, Bucket bucket) {
        sb.append("{\"second\":").append(bucket.second());
        sb.append(",\"due\":").append(bucket.due());
        sb.append(",\"started\":").append(bucket.started());
        sb.append(",\"completed\":").append(bucket.completed());
        sb.append(",\"late\":").append(bucket.late());
        sb.append(",\"maxJitterNanos\":").append(bucket.maxJitterNanos()).append('}');
    }

    /**
     * Appends canonical JSON for {@link Counts}.
     *
     * @param sb target builder
     * @param counts sealed counts
     */
    public static void appendCounts(StringBuilder sb, Counts counts) {
        sb.append("{\"scheduled\":").append(counts.scheduled());
        sb.append(",\"started\":").append(counts.started());
        sb.append(",\"succeeded\":").append(counts.succeeded());
        sb.append(",\"failed\":").append(counts.failed());
        sb.append(",\"cancelled\":").append(counts.cancelled());
        sb.append(",\"skipped\":").append(counts.skipped());
        sb.append(",\"retried\":").append(counts.retried());
        sb.append(",\"warmup\":").append(counts.warmup());
        sb.append(",\"activeNanos\":").append(counts.activeNanos());
        sb.append(",\"buckets\":[");
        List<Bucket> buckets = counts.buckets();
        for (int i = 0; i < buckets.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            appendBucket(sb, buckets.get(i));
        }
        sb.append("]}");
    }

    /**
     * Appends canonical JSON for a {@link Finding}, omitting {@code index} when absent.
     *
     * @param sb target builder
     * @param finding discrepancy finding
     */
    public static void appendFinding(StringBuilder sb, Finding finding) {
        sb.append("{\"code\":");
        appendJsonString(sb, finding.code());
        sb.append(",\"expected\":");
        appendJsonString(sb, finding.expected());
        sb.append(",\"actual\":");
        appendJsonString(sb, finding.actual());
        if (finding.index().isPresent()) {
            sb.append(",\"index\":").append(finding.index().getAsLong());
        }
        sb.append('}');
    }

    /**
     * Serializes a {@link Finding} into compact canonical JSON.
     *
     * @param finding discrepancy finding
     * @return compact canonical JSON string
     */
    public static String canonicalFindingJson(Finding finding) {
        StringBuilder sb = new StringBuilder();
        appendFinding(sb, finding);
        return sb.toString();
    }

    /**
     * Appends canonical JSON for an {@link Evidence} record.
     *
     * @param sb target builder
     * @param ev evidence record
     */
    public static void appendEvidence(StringBuilder sb, Evidence ev) {
        sb.append("{\"identity\":");
        appendIdentity(sb, ev.identity());
        sb.append(",\"key\":");
        appendScenarioKey(sb, ev.key());
        sb.append(",\"producer\":");
        appendJsonString(sb, ev.producer());
        sb.append(",\"toolVersion\":");
        appendJsonString(sb, ev.toolVersion());
        sb.append(",\"start\":");
        appendJsonString(sb, ev.start().toString());
        sb.append(",\"end\":");
        appendJsonString(sb, ev.end().toString());
        sb.append(",\"exit\":").append(ev.exit());
        sb.append(",\"verdict\":");
        appendJsonString(sb, ev.verdict().name());
        sb.append(",\"counts\":");
        appendCounts(sb, ev.counts());
        sb.append(",\"rawSha256\":");
        appendJsonString(sb, ev.rawSha256());
        sb.append(",\"environmentDigest\":");
        appendJsonString(sb, ev.environmentDigest());
        sb.append(",\"cleanupRef\":");
        appendJsonString(sb, ev.cleanupRef());
        sb.append(",\"findings\":[");
        List<Finding> findings = ev.findings();
        for (int i = 0; i < findings.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            appendFinding(sb, findings.get(i));
        }
        sb.append("]}");
    }

    /**
     * Serializes one {@link Evidence} record into compact canonical JSON.
     *
     * @param ev evidence record
     * @return compact canonical JSON string
     */
    public static String canonicalEvidenceJson(Evidence ev) {
        StringBuilder sb = new StringBuilder();
        appendEvidence(sb, ev);
        return sb.toString();
    }

    /**
     * Returns a new list of evidence records sorted per {@link Decision} rules: scenario
     * {@code id}, {@code target}, {@code producer}, {@code job}, and numeric {@code attempt},
     * breaking ties by canonical UTF-8 JSON bytes.
     *
     * @param records input evidence list
     * @return canonically sorted evidence list
     */
    public static List<Evidence> sortEvidence(List<Evidence> records) {
        Objects.requireNonNull(records, "records");
        List<Evidence> copy = new ArrayList<>(records.size());
        for (Evidence ev : records) {
            copy.add(Objects.requireNonNull(ev, "evidence element"));
        }
        copy.sort(evidenceComparator());
        return copy;
    }

    /**
     * Returns the canonical comparator for {@link Evidence} records.
     *
     * @return evidence comparator
     */
    public static Comparator<Evidence> evidenceComparator() {
        return (a, b) -> {
            int cmp = Validation.compareScenarioKey(a.key(), b.key());
            if (cmp != 0) {
                return cmp;
            }
            cmp = Validation.compareUtf8(a.producer(), b.producer());
            if (cmp != 0) {
                return cmp;
            }
            cmp = Validation.compareUtf8(a.identity().job(), b.identity().job());
            if (cmp != 0) {
                return cmp;
            }
            cmp = Integer.compare(a.identity().attempt(), b.identity().attempt());
            if (cmp != 0) {
                return cmp;
            }
            return Validation.compareUtf8(canonicalEvidenceJson(a), canonicalEvidenceJson(b));
        };
    }

    /**
     * Serializes an evidence list (sorted canonically first) as a compact JSON array.
     *
     * @param records evidence records in any order
     * @return compact canonical JSON array string
     */
    public static String canonicalEvidenceArrayJson(List<Evidence> records) {
        List<Evidence> sorted = sortEvidence(records);
        StringBuilder sb = new StringBuilder();
        sb.append('[');
        for (int i = 0; i < sorted.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            appendEvidence(sb, sorted.get(i));
        }
        sb.append(']');
        return sb.toString();
    }

    /**
     * Computes the canonical SHA-256 digest of the canonically sorted evidence array.
     *
     * @param records evidence records in any order
     * @return lowercase 64-hex SHA-256 digest
     */
    public static String evidenceArrayDigest(List<Evidence> records) {
        return sha256Hex(canonicalEvidenceArrayJson(records));
    }

    /**
     * Appends canonical JSON for a {@link Decision}.
     *
     * @param sb target builder
     * @param decision gate decision
     */
    public static void appendDecision(StringBuilder sb, Decision decision) {
        sb.append("{\"verdict\":");
        appendJsonString(sb, decision.verdict().name());
        sb.append(",\"findings\":[");
        List<Finding> findings = decision.findings();
        for (int i = 0; i < findings.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            appendFinding(sb, findings.get(i));
        }
        sb.append("],\"evidenceDigest\":");
        appendJsonString(sb, decision.evidenceDigest());
        sb.append('}');
    }

    /**
     * Serializes the authoritative v1 JSON report ({@code schemaVersion=1, decision, records})
     * with canonically sorted records.
     *
     * @param decision gate decision
     * @param records evidence records
     * @return compact canonical v1 JSON report string
     */
    public static String canonicalV1ReportJson(Decision decision, List<Evidence> records) {
        List<Evidence> sorted = sortEvidence(records);
        StringBuilder sb = new StringBuilder();
        sb.append("{\"schemaVersion\":1,\"decision\":");
        appendDecision(sb, decision);
        sb.append(",\"records\":[");
        for (int i = 0; i < sorted.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            appendEvidence(sb, sorted.get(i));
        }
        sb.append("]}");
        return sb.toString();
    }

    /**
     * Serializes a sorted list of attachment descriptors ({@code name, size, sha256}) into compact
     * canonical JSON.
     *
     * @param attachments map of attachment name to size and SHA-256 pair
     * @return compact canonical JSON array string
     */
    public static String canonicalAttachmentsJson(Map<String, AttachmentRecord> attachments) {
        List<String> names = new ArrayList<>(attachments.keySet());
        names.sort(Validation::compareUtf8);
        StringBuilder sb = new StringBuilder();
        sb.append('[');
        for (int i = 0; i < names.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            String name = names.get(i);
            AttachmentRecord rec = attachments.get(name);
            sb.append("{\"name\":");
            appendJsonString(sb, name);
            sb.append(",\"size\":").append(rec.size());
            sb.append(",\"sha256\":");
            appendJsonString(sb, rec.sha256());
            sb.append('}');
        }
        sb.append(']');
        return sb.toString();
    }

    /**
     * Immutable attachment inventory descriptor stored in {@code attachments.json}.
     *
     * @param size raw byte length of the attachment
     * @param sha256 lowercase 64-hex SHA-256 digest of the attachment bytes
     */
    public record AttachmentRecord(long size, String sha256) {
        /**
         * Validates nonnegativity of size and SHA-256 digest syntax.
         *
         * @param size byte length
         * @param sha256 lowercase 64-hex SHA-256 digest
         */
        public AttachmentRecord {
            if (size < 0L) {
                throw new IllegalArgumentException("Attachment size must be nonnegative");
            }
            Validation.requireSha256(sha256, "sha256");
        }
    }
}
