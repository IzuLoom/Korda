package io.github.izuloom.korda.execution;

import io.github.izuloom.korda.execution.internal.Validation;
import io.github.izuloom.korda.workspace.BlobRef;
import io.github.izuloom.korda.workspace.FileRef;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Immutable command invocation binding a registered tool, ordered argument vector, working
 * directory reference, versioned environment references, standard input mode, and optional script
 * blob reference.
 *
 * <p>Arguments are preserved verbatim without implicit shell interpretation.
 *
 * @param tool registered executable tool reference
 * @param argv ordered argument tokens (at most 1024 entries and 128 KiB combined UTF-8, no NUL)
 * @param cwd logical working directory reference within the execution workspace
 * @param environmentRefs immutable map of at most 128 non-aliasing versioned environment references
 * @param stdin standard input mode ({@link InputMode#CLOSED} or {@link InputMode#STREAM})
 * @param script optional immutable script content reference requiring an approved interpreter
 */
public record Command(
        ToolRef tool,
        List<String> argv,
        FileRef cwd,
        Map<String, String> environmentRefs,
        InputMode stdin,
        Optional<BlobRef> script) {
    /**
     * Validates all components, argument limits, environment non-aliasing rules, and defensively
     * copies collections.
     *
     * @throws NullPointerException if any component or collection element is null
     * @throws IllegalArgumentException if argument, environment, or UTF-8 rules are violated
     */
    public Command {
        Objects.requireNonNull(tool, "tool");
        argv = Validation.validateAndCopyArgv(argv);
        Objects.requireNonNull(cwd, "cwd");
        environmentRefs = Validation.validateAndCopyEnvironmentRefs(environmentRefs);
        Objects.requireNonNull(stdin, "stdin");
        Objects.requireNonNull(script, "script");
    }

    /**
     * Renders this command in redacted form without exposing arguments or environment references.
     *
     * @return {@code "Command[redacted]"}
     */
    @Override
    public final String toString() {
        return "Command[redacted]";
    }
}
