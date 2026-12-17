package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Committed immutable message node on a session branch.
 *
 * <p>Part identifiers are unique within the message. Message parts are redacted by
 * {@link #toString()} to avoid exposing raw user or assistant content in diagnostics.</p>
 *
 * @param id the unique message identifier
 * @param parentId optional identifier of the preceding message on the branch
 * @param branchId the branch identifier containing this message
 * @param role the conversational role of the message author
 * @param parts immutable ordered list of typed message parts with unique part identifiers
 * @param status the lifecycle visibility status of the message
 * @param source non-blank provenance label identifying who produced the message
 * @param createdAt UTC instant when the message was committed
 * @param revision nonnegative monotonic revision number
 */
public record Message(
        MessageId id,
        Optional<MessageId> parentId,
        BranchId branchId,
        Role role,
        List<Part> parts,
        MessageStatus status,
        String source,
        Instant createdAt,
        long revision) {

    /** Validates all fields, copies the parts list, and enforces unique part IDs synchronously. */
    public Message {
        Validation.requireNonNull(id, "id");
        Validation.requireOptional(parentId, "parentId");
        Validation.requireNonNull(branchId, "branchId");
        Validation.requireNonNull(role, "role");
        parts = Validation.copyList(parts, "parts");
        Set<String> seenPartIds = new HashSet<>();
        for (Part part : parts) {
            if (!seenPartIds.add(part.id())) {
                throw new IllegalArgumentException("duplicate part id: " + part.id());
            }
        }
        Validation.requireNonNull(status, "status");
        Validation.requireNonBlank(source, "source");
        Validation.requireNonNull(createdAt, "createdAt");
        Validation.requireNonNegative(revision, "revision");
    }

    /**
     * Returns a redacted diagnostic representation that omits message part payloads.
     *
     * @return a redacted string summary of this message
     */
    @Override
    public final String toString() {
        return "Message[id=" + id
                + ", parentId=" + parentId
                + ", branchId=" + branchId
                + ", role=" + role
                + ", partCount=" + parts.size()
                + ", status=" + status
                + ", source=" + source
                + ", createdAt=" + createdAt
                + ", revision=" + revision + "]";
    }
}
