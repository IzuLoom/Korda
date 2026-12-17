package io.github.izuloom.korda.skills.internal;

import io.github.izuloom.korda.skills.Manifest;
import io.github.izuloom.korda.skills.Scope;
import io.github.izuloom.korda.skills.SkillError;
import io.github.izuloom.korda.skills.SkillException;
import io.github.izuloom.korda.skills.SkillFile;
import io.github.izuloom.korda.skills.SkillId;
import io.github.izuloom.korda.skills.SkillSource;
import io.github.izuloom.korda.skills.Verification;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Validates pinned skill manifest structure, limits, canonical RFC 8785 digests, and full-package
 * content hashes without normalizing file bytes.
 */
public final class PackageVerifier {
    /** Maximum number of packages allowed in a single discovery listing. */
    public static final int MAX_PACKAGES_PER_DISCOVERY = 128;

    /** Maximum number of files allowed in a single skill manifest. */
    public static final int MAX_FILES_PER_PACKAGE = 512;

    /** Maximum allowed byte length for {@code SKILL.md}. */
    public static final long MAX_SKILL_MD_BYTES = 256L * 1024L;

    /** Maximum allowed byte length for any non-{@code SKILL.md} resource file. */
    public static final long MAX_RESOURCE_BYTES = 1024L * 1024L;

    /** Maximum allowed combined byte length for all files in a single package. */
    public static final long MAX_PACKAGE_BYTES = 8L * 1024L * 1024L;

    /** Canonical path of the mandatory root skill document. */
    public static final String SKILL_MD_PATH = "SKILL.md";

    /** Prevents instantiation of this stateless verifier utility. */
    private PackageVerifier() {
        throw new AssertionError("No instances");
    }

    /**
     * Full-package verification outcome combining the public {@link Verification} receipt and the
     * parsed {@link FrontMatter.ParsedHeader} extracted from verified {@code SKILL.md} bytes.
     *
     * @param verification immutable verification receipt covering all files and bytes
     * @param header parsed frontmatter header validated against the manifest identity
     */
    public record VerifiedPackage(Verification verification, FrontMatter.ParsedHeader header) {}

    /**
     * Validates a manifest's file count, ASCII case-fold collision safety, single root
     * {@code SKILL.md} presence, per-file and total byte ceilings (using checked additions), and
     * exact RFC 8785 canonical digest before opening any stream.
     *
     * @param manifest externally supplied manifest to validate
     * @throws SkillException with {@link SkillError#LIMIT}, {@link SkillError#UNSAFE_SOURCE},
     *     {@link SkillError#MALFORMED}, or {@link SkillError#DIGEST_CHANGED} on violation
     */
    public static void validateManifest(Manifest manifest) {
        SkillId id = manifest.id();
        List<SkillFile> files = manifest.files();
        if (files.size() > MAX_FILES_PER_PACKAGE) {
            throw new SkillException(
                    SkillError.LIMIT,
                    SkillValidation.safeDiagnostic(SkillError.LIMIT, id, "Manifest exceeds 512 file limit"));
        }

        Set<String> caseFolded = new HashSet<>(files.size());
        int skillMdCount = 0;
        long totalBytes = 0L;

        for (SkillFile file : files) {
            String lowered = file.path().toLowerCase(Locale.ROOT);
            if (!caseFolded.add(lowered)) {
                throw new SkillException(
                        SkillError.UNSAFE_SOURCE,
                        SkillValidation.safeDiagnostic(SkillError.UNSAFE_SOURCE, id, "Case-fold path collision in manifest"));
            }
            boolean isSkillMd = SKILL_MD_PATH.equals(file.path());
            if (isSkillMd) {
                skillMdCount++;
                if (file.length() > MAX_SKILL_MD_BYTES) {
                    throw new SkillException(
                            SkillError.LIMIT,
                            SkillValidation.safeDiagnostic(SkillError.LIMIT, id, "SKILL.md exceeds 256 KiB limit"));
                }
            } else if (file.length() > MAX_RESOURCE_BYTES) {
                throw new SkillException(
                        SkillError.LIMIT,
                        SkillValidation.safeDiagnostic(SkillError.LIMIT, id, "Resource exceeds 1 MiB limit"));
            }
            try {
                totalBytes = Math.addExact(totalBytes, file.length());
            } catch (ArithmeticException overflow) {
                throw new SkillException(
                        SkillError.LIMIT,
                        SkillValidation.safeDiagnostic(SkillError.LIMIT, id, "Package total byte count overflow"));
            }
            if (totalBytes > MAX_PACKAGE_BYTES) {
                throw new SkillException(
                        SkillError.LIMIT,
                        SkillValidation.safeDiagnostic(SkillError.LIMIT, id, "Package exceeds 8 MiB limit"));
            }
        }

        if (skillMdCount != 1) {
            throw new SkillException(
                    SkillError.MALFORMED,
                    SkillValidation.safeDiagnostic(SkillError.MALFORMED, id, "Manifest must declare exactly one root SKILL.md"));
        }

        String computedDigest = SkillValidation.computeManifestDigest(manifest);
        if (!computedDigest.equals(manifest.digest())) {
            throw new SkillException(
                    SkillError.DIGEST_CHANGED,
                    SkillValidation.safeDiagnostic(SkillError.DIGEST_CHANGED, id, "Manifest digest does not match canonical manifest"));
        }
    }

    /**
     * Locates a declared {@link SkillFile} entry in {@code manifest} by exact canonical path.
     *
     * @param manifest validated manifest
     * @param relativePath canonical relative path
     * @return matching {@link SkillFile}, or {@code null} if undeclared
     */
    public static SkillFile findDeclaredFile(Manifest manifest, String relativePath) {
        for (SkillFile file : manifest.files()) {
            if (file.path().equals(relativePath)) {
                return file;
            }
        }
        return null;
    }

    /**
     * Verifies manifest invariants and streams every declared file in lexical path order through
     * {@code reader}, validating exact byte length, over-read overflow, SHA-256 content digest,
     * and {@code SKILL.md} frontmatter without normalizing bytes.
     *
     * @param source host-supplied snapshot source
     * @param manifest trusted manifest to verify
     * @param scope authenticated caller scope
     * @param reader catalog snapshot reader owning stream lifecycles
     * @param handle operation cancellation handle
     * @return full verification receipt and parsed header
     */
    public static VerifiedPackage verifyPackage(
            SkillSource source,
            Manifest manifest,
            Scope scope,
            SnapshotReader reader,
            SnapshotReader.OperationHandle handle) {
        validateManifest(manifest);
        long totalVerifiedBytes = 0L;
        int totalVerifiedFiles = 0;
        byte[] verifiedSkillMd = null;

        for (SkillFile file : manifest.files()) {
            boolean isSkillMd = SKILL_MD_PATH.equals(file.path());
            byte[] captured = reader.streamAndVerifyEntry(source, manifest, file, scope, handle, isSkillMd);
            if (isSkillMd) {
                verifiedSkillMd = captured;
            }
            totalVerifiedBytes = Math.addExact(totalVerifiedBytes, file.length());
            totalVerifiedFiles++;
        }

        if (verifiedSkillMd == null) {
            throw new SkillException(
                    SkillError.MALFORMED,
                    SkillValidation.safeDiagnostic(SkillError.MALFORMED, manifest.id(), "Missing verified SKILL.md"));
        }

        FrontMatter.ParsedHeader header = FrontMatter.parseFromBytes(verifiedSkillMd, manifest.id());
        Verification verification = new Verification(manifest.id(), manifest.digest(), totalVerifiedBytes, totalVerifiedFiles);
        return new VerifiedPackage(verification, header);
    }
}
