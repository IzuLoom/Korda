package lab.bootstrap;

import java.util.regex.Pattern;

/**
 * Selects the coordinate shared by both SignalR publications. The checkout SHA is still
 * recorded independently in every manifest and checked against Git by each reader.
 *
 * @param release exact stable version requested by the release job, or {@code null} for SHA qualification
 */
public record PublicationVersion(String release) {
    private static final String VARIABLE = "KORDA_SIGNALR_RELEASE_VERSION";
    private static final String PREFIX = "0.1.0-sr.";
    private static final Pattern STABLE = Pattern.compile("(?:0|[1-9][0-9]*)(?:\\.(?:0|[1-9][0-9]*)){2}");
    private static final Pattern COMMIT = Pattern.compile("[0-9a-f]{40}");

    /** Rejects malformed release requests, including empty values, before any staging path is used. */
    public PublicationVersion {
        if (release != null && !STABLE.matcher(release).matches()) {
            throw new IllegalArgumentException(VARIABLE + " must be a canonical MAJOR.MINOR.PATCH version");
        }
    }

    /** Reads the requested version from the invoking job independently of the candidate being inspected. */
    public static PublicationVersion current() {
        return new PublicationVersion(System.getenv(VARIABLE));
    }

    /**
     * Resolves the publication coordinate for a fully identified checkout in either mode.
     *
     * @param head complete lowercase Korda commit SHA
     * @return the requested release or the qualification version containing this commit
     */
    public String forCommit(String head) {
        if (head == null || !COMMIT.matcher(head).matches()) {
            throw new IllegalArgumentException("Malformed Korda HEAD SHA: " + head);
        }
        return release == null ? PREFIX + head : release;
    }

    /**
     * Validates a standalone staging path before the full manifest is available.
     * The manifest additionally binds a qualification suffix to its exact checkout.
     *
     * @param version expected version directory for both publications
     */
    public void requireStaged(String version) {
        boolean valid = release != null ? release.equals(version)
            : version != null && version.startsWith(PREFIX) && COMMIT.matcher(version.substring(PREFIX.length())).matches();
        if (!valid) {
            throw new IllegalArgumentException("Expected staged SignalR version "
                + (release == null ? PREFIX + "<40-hex>" : release) + ", got " + version);
        }
    }
}
