package io.github.izuloom.korda.workspace.internal;

import io.github.izuloom.korda.workspace.Access;
import io.github.izuloom.korda.workspace.Area;
import io.github.izuloom.korda.workspace.CallContext;
import io.github.izuloom.korda.workspace.FileRef;
import io.github.izuloom.korda.workspace.Grant;
import io.github.izuloom.korda.workspace.WorkspaceRef;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Per-area exact-segment prefix trie for evaluating workspace grants and checking context
 * attenuation.
 *
 * <p>Matching walks from the area root along exact logical segments and replaces the effective
 * grant whenever a deeper explicit grant exists. A narrower subtree therefore overrides any
 * broader parent grant without inheriting missing rights.
 */
public final class GrantIndex {
    private final WorkspaceRef workspace;
    private final EnumMap<Area, Node> roots;

    /**
     * Builds an immutable grant trie for the validated grants of one workspace.
     *
     * @param workspace owning workspace reference
     * @param grants validated non-empty list of distinct grants bound to {@code workspace}
     */
    public GrantIndex(WorkspaceRef workspace, List<Grant> grants) {
        this.workspace = Objects.requireNonNull(workspace, "workspace");
        Objects.requireNonNull(grants, "grants");
        this.roots = new EnumMap<>(Area.class);
        for (Grant grant : grants) {
            if (!grant.subtree().workspace().equals(workspace)) {
                throw new IllegalArgumentException("grant workspace mismatch");
            }
            Node node = roots.computeIfAbsent(grant.subtree().area(), ignored -> new Node());
            for (String segment : grant.subtree().segments()) {
                node = node.children.computeIfAbsent(segment, ignored -> new Node());
            }
            if (node.rights != null) {
                throw new IllegalArgumentException("duplicate grant subtree");
            }
            node.rights = grant.rights();
        }
    }

    /**
     * Evaluates whether the deepest matching grant for {@code target} contains {@code required}.
     *
     * @param target logical directory or file reference
     * @param required requested access right
     * @return {@code true} only when {@code target} belongs to this workspace and the most specific grant allows {@code required}
     */
    public boolean permits(FileRef target, Access required) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(required, "required");
        if (!workspace.equals(target.workspace())) {
            return false;
        }
        Node current = roots.get(target.area());
        if (current == null) {
            return false;
        }
        Set<Access> effective = current.rights;
        for (String segment : target.segments()) {
            Node next = current.children.get(segment);
            if (next == null) {
                break;
            }
            current = next;
            if (current.rights != null) {
                effective = current.rights;
            }
        }
        return effective != null && effective.contains(required);
    }

    /**
     * Checks whether {@code call} is a valid attenuation of {@code authority}: matching subject,
     * non-empty scope subset, and deadline no later than the authority deadline.
     *
     * @param authority bound session or original lease authority
     * @param call caller context for the current operation
     * @return {@code true} if {@code call} does not widen subject, scopes, or deadline
     */
    public static boolean isAttenuation(CallContext authority, CallContext call) {
        Objects.requireNonNull(authority, "authority");
        Objects.requireNonNull(call, "call");
        if (!authority.subject().equals(call.subject())) {
            return false;
        }
        if (call.scopes().isEmpty() || !authority.scopes().containsAll(call.scopes())) {
            return false;
        }
        return !call.deadline().isAfter(authority.deadline());
    }

    /** Internal trie node keyed by exact segment names. */
    private static final class Node {
        private final Map<String, Node> children = new HashMap<>();
        private Set<Access> rights;

        /** Creates an empty trie node with no explicit grant. */
        private Node() {}
    }
}
