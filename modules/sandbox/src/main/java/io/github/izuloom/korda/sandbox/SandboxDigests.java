package io.github.izuloom.korda.sandbox;

import io.github.izuloom.korda.workspace.Grant;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Deterministic SHA-256 framing functions for {@link Launch} and unexpanded {@link SandboxSpec}
 * records using the Workspace big-endian length-prefixed binary encoding.
 */
public final class SandboxDigests {

    private static final String DOMAIN_LAUNCH = "sandbox/launch/1";
    private static final String DOMAIN_SPEC = "sandbox/spec/1";

    /** Prevents instantiation of this stateless digest utility. */
    private SandboxDigests() {}

    /**
     * Computes the lowercase SHA-256 hex digest of {@code launch} under domain
     * {@code sandbox/launch/1}, preserving {@code argv} order and sorting {@code environmentRefs}
     * keys by unsigned UTF-8 bytes.
     *
     * @param launch validated launch specification
     * @return 64-character lowercase SHA-256 hex digest
     * @throws NullPointerException if {@code launch} is null
     */
    public static String launch(Launch launch) {
        Objects.requireNonNull(launch, "launch");
        return SandboxValidation.sha256Hex(encodeLaunch(launch));
    }

    /**
     * Computes the lowercase SHA-256 hex digest of the unexpanded {@code spec} under domain
     * {@code sandbox/spec/1}, sorting grants by unsigned encoded subtree path bytes, rights by
     * enum name, environment keys by unsigned UTF-8 bytes, and requirements by feature name.
     *
     * @param spec validated sandbox specification
     * @return 64-character lowercase SHA-256 hex digest
     * @throws NullPointerException if {@code spec} is null
     */
    public static String spec(SandboxSpec spec) {
        Objects.requireNonNull(spec, "spec");
        return SandboxValidation.sha256Hex(encodeSpec(spec));
    }

    /**
     * Encodes {@code launch} into exact canonical WS-A framed bytes.
     *
     * @param launch validated launch specification
     * @return canonical framed bytes
     */
    static byte[] encodeLaunch(Launch launch) {
        SandboxValidation.FrameWriter out = new SandboxValidation.FrameWriter();
        out.writeString(DOMAIN_LAUNCH);
        out.writeString(launch.toolId());
        out.writeString(launch.toolDigest());
        out.writeFileRef(launch.cwd());
        out.writeU32(launch.argv().size());
        for (String arg : launch.argv()) {
            out.writeString(arg);
        }

        List<Map.Entry<String, String>> sortedEnv = new ArrayList<>(launch.environmentRefs().entrySet());
        sortedEnv.sort(
                Comparator.comparing(
                        e -> e.getKey().getBytes(StandardCharsets.UTF_8),
                        Arrays::compareUnsigned));
        out.writeU32(sortedEnv.size());
        for (Map.Entry<String, String> entry : sortedEnv) {
            out.writeString(entry.getKey());
            out.writeString(entry.getValue());
        }

        if (launch.script().isPresent()) {
            out.writeBool(true);
            out.writeBlobRef(launch.script().get());
        } else {
            out.writeBool(false);
        }
        out.writeI64(launch.timeout().toMillis());
        return out.toByteArray();
    }

    /**
     * Encodes unexpanded {@code spec} into exact canonical WS-A framed bytes.
     *
     * @param spec validated sandbox specification
     * @return canonical framed bytes
     */
    static byte[] encodeSpec(SandboxSpec spec) {
        record EncodedGrant(byte[] subtreeBytes, List<String> sortedRights) {}

        List<EncodedGrant> encodedGrants = new ArrayList<>(spec.grants().size());
        for (Grant grant : spec.grants()) {
            byte[] subtreeBytes = SandboxValidation.encodeFileRef(grant.subtree());
            List<String> sortedRights =
                    grant.rights().stream().map(Enum::name).sorted().toList();
            encodedGrants.add(new EncodedGrant(subtreeBytes, sortedRights));
        }
        encodedGrants.sort((a, b) -> Arrays.compareUnsigned(a.subtreeBytes, b.subtreeBytes));

        List<byte[]> sortedEnvKeys = new ArrayList<>(spec.environmentKeys().size());
        for (String key : spec.environmentKeys()) {
            sortedEnvKeys.add(key.getBytes(StandardCharsets.UTF_8));
        }
        sortedEnvKeys.sort(Arrays::compareUnsigned);

        List<Requirement> sortedReqs = new ArrayList<>(spec.requirements());
        sortedReqs.sort(
                Comparator.comparing(
                        r -> r.feature().name().getBytes(StandardCharsets.UTF_8),
                        Arrays::compareUnsigned));

        SandboxValidation.FrameWriter out = new SandboxValidation.FrameWriter();
        out.writeString(DOMAIN_SPEC);
        out.writeWorkspaceRef(spec.workspace());
        out.writeU32(encodedGrants.size());
        for (EncodedGrant eg : encodedGrants) {
            out.writeRaw(eg.subtreeBytes);
            out.writeU32(eg.sortedRights.size());
            for (String right : eg.sortedRights) {
                out.writeString(right);
            }
        }
        out.writeString(spec.toolId());
        out.writeString(spec.toolDigest());
        out.writeU32(sortedEnvKeys.size());
        for (byte[] keyBytes : sortedEnvKeys) {
            out.writeBytes(keyBytes);
        }
        out.writeU32(sortedReqs.size());
        for (Requirement req : sortedReqs) {
            out.writeString(req.feature().name());
            out.writeString(req.value());
            out.writeBool(req.required());
        }
        out.writeString(spec.mode().name());
        out.writeI64(spec.ttl().toMillis());
        out.writeString(spec.policyDigest());
        out.writeString(spec.launchDigest());
        return out.toByteArray();
    }
}
