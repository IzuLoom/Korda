package io.github.izuloom.korda.sandbox;

import io.github.izuloom.korda.workspace.BlobRef;
import io.github.izuloom.korda.workspace.FileRef;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Immutable process launch specification binding a registered tool, pinned working directory, exact
 * ordered argument vector, immutable versioned environment references, optional immutable script
 * blob, and positive millisecond execution timeout.
 *
 * @param toolId opaque identifier of the registered tool
 * @param toolDigest 64-character lowercase hex SHA-256 digest of the tool installation
 * @param cwd logical working directory inside a granted workspace area
 * @param argv immutable ordered argument vector passed verbatim without shell interpolation
 * @param environmentRefs immutable map of allowed variable names to immutable versioned references
 * @param script optional immutable script content reference
 * @param timeout execution timeout in whole milliseconds (1 ms to 24 h)
 */
public record Launch(
        String toolId,
        String toolDigest,
        FileRef cwd,
        List<String> argv,
        Map<String, String> environmentRefs,
        Optional<BlobRef> script,
        Duration timeout) {

    /**
     * Validates all components, rejects NUL bytes or malformed UTF-8 in {@code argv}, rejects
     * mutable or host-managed environment entries, and defensively copies collections.
     *
     * @throws NullPointerException if any component, argument, or map entry is null
     * @throws IllegalArgumentException if any identifier, digest, argument, environment reference, or timeout is invalid
     */
    public Launch {
        SandboxValidation.requireId(toolId, "toolId");
        SandboxValidation.requireHex64(toolDigest, "toolDigest");
        Objects.requireNonNull(cwd, "cwd");
        Objects.requireNonNull(argv, "argv");
        List<String> argCopy = new ArrayList<>(argv.size());
        for (String arg : argv) {
            Objects.requireNonNull(arg, "argv element");
            if (arg.indexOf('\0') >= 0) {
                throw new IllegalArgumentException("argv element must not contain NUL byte");
            }
            SandboxValidation.encodeStrictUtf8(arg, "argv element");
            argCopy.add(arg);
        }
        argv = List.copyOf(argCopy);
        environmentRefs = SandboxValidation.validateAndCopyEnvRefs(environmentRefs);
        Objects.requireNonNull(script, "script");
        SandboxValidation.requirePositiveDuration(timeout, "timeout");
    }

    /**
     * Renders this launch request in redacted form.
     *
     * @return {@code "Launch[redacted]"}
     */
    @Override
    public final String toString() {
        return "Launch[redacted]";
    }
}
