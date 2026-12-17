package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Revision request replacing a committed message by creating a sibling node on a new branch.
 *
 * <p>Part identifiers must be unique within the replacement list. Part payloads are redacted by
 * {@link #toString()}.</p>
 *
 * @param id the identifier of the committed message being revised
 * @param replacement immutable ordered list of replacement message parts with unique part identifiers
 * @param reason non-blank reason explaining the revision
 */
public record MessageEdit(
        MessageId id,
        List<Part> replacement,
        String reason) {

    /** Validates fields, copies replacement parts, and enforces unique part IDs synchronously. */
    public MessageEdit {
        Validation.requireNonNull(id, "id");
        replacement = Validation.copyList(replacement, "replacement");
        Set<String> seenPartIds = new HashSet<>();
        for (Part part : replacement) {
            if (!seenPartIds.add(part.id())) {
                throw new IllegalArgumentException("duplicate part id: " + part.id());
            }
        }
        Validation.requireNonBlank(reason, "reason");
    }

    /**
     * Returns a redacted diagnostic representation that omits replacement part payloads.
     *
     * @return a redacted string summary of this message edit
     */
    @Override
    public final String toString() {
        return "MessageEdit[id=" + id
                + ", replacementCount=" + replacement.size()
                + ", reason=" + reason + "]";
    }
}
