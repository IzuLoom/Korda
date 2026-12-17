package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Uncommitted message draft submitted for append onto a session branch.
 *
 * <p>Part identifiers must be unique within the draft. Part payloads are redacted by
 * {@link #toString()} to avoid leaking user or assistant text in diagnostics.</p>
 *
 * @param branchId the target branch identifier
 * @param role the conversational role of the message
 * @param parts immutable ordered list of typed message parts with unique part identifiers
 * @param source non-blank provenance label identifying the message source
 */
public record MessageDraft(
        BranchId branchId,
        Role role,
        List<Part> parts,
        String source) {

    /** Validates fields, copies the parts list, and enforces unique part IDs synchronously. */
    public MessageDraft {
        Validation.requireNonNull(branchId, "branchId");
        Validation.requireNonNull(role, "role");
        parts = Validation.copyList(parts, "parts");
        Set<String> seenPartIds = new HashSet<>();
        for (Part part : parts) {
            if (!seenPartIds.add(part.id())) {
                throw new IllegalArgumentException("duplicate part id: " + part.id());
            }
        }
        Validation.requireNonBlank(source, "source");
    }

    /**
     * Returns a redacted diagnostic representation that omits message part payloads.
     *
     * @return a redacted string summary of this message draft
     */
    @Override
    public final String toString() {
        return "MessageDraft[branchId=" + branchId
                + ", role=" + role
                + ", partCount=" + parts.size()
                + ", source=" + source + "]";
    }
}
