package io.github.izuloom.korda.mxc.internal.policy;

import io.github.izuloom.korda.mxc.ErrorCode;
import io.github.izuloom.korda.mxc.MxcException;
import io.github.izuloom.korda.mxc.StdioMode;
import io.github.izuloom.korda.mxc.config.JsonValue;
import io.github.izuloom.korda.mxc.internal.loading.RuntimeTarget;
import io.github.izuloom.korda.mxc.internal.platform.JsonFields;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Local backend scope gate after exact structural and expected-phase validation. */
public final class ExecutionPreflight {
    /** Native containment names accepted by Linux request preflight. */
    private static final Set<String> LINUX = Set.of("process", "bubblewrap", "lxc");
    /** Native containment names accepted by macOS request preflight. */
    private static final Set<String> MACOS = Set.of("process", "seatbelt", "macos_sandbox");
    /** Native containment names accepted by Windows request preflight. */
    private static final Set<String> WINDOWS = Set.of("process", "processcontainer", "wslc", "isolation_session");
    /** Container identifier prefixes that require optional Windows backends. */
    private static final Set<String> OPTIONAL_WINDOWS_PREFIXES = Set.of("iso", "wslc");
    /** Container identifier prefixes for backends outside the qualified runtime surface. */
    private static final Set<String> UNAVAILABLE_PREFIXES = Set.of("microvm", "wsb", "w365");
    /** Policy block keys specific to Windows backends. */
    private static final Set<String> WINDOWS_BLOCKS = Set.of("processContainer", "wslc", "isolationSession");
    /** Policy block keys specific to Linux backends. */
    private static final Set<String> LINUX_BLOCKS = Set.of("bubblewrap", "lxc");
    /** Policy block keys specific to macOS backends. */
    private static final Set<String> MACOS_BLOCKS = Set.of("seatbelt", "macos_sandbox");
    /** Policy block keys for unqualified backends. */
    private static final Set<String> UNAVAILABLE_BLOCKS = Set.of("appContainer", "hyperlight", "microvm",
            "windowsSandbox", "w365Agents");
    /** Prevents construction of the execution request validator. */
    private ExecutionPreflight() {}

    /** Checks backend and policy compatibility against the current platform and requested stdio mode. */
    public static void check(JsonValue.ObjectValue request, StdioMode stdio) {
        Map<String, JsonValue> fields = request.values();
        JsonValue containment = fields.get("containment");
        String backend = containment == null ? "process" : JsonFields.string(containment);
        boolean mac = RuntimeTarget.isMacOs();
        boolean windows = RuntimeTarget.isWindows();
        if (!(windows ? WINDOWS : mac ? MACOS : LINUX).contains(backend)) throw refusal(ErrorCode.UNSUPPORTED_CONTAINMENT,
                "The requested containment has no route on this host");
        if (UNAVAILABLE_BLOCKS.stream().anyMatch(fields::containsKey)
                || !windows && WINDOWS_BLOCKS.stream().anyMatch(fields::containsKey)
                || (windows || mac) && LINUX_BLOCKS.stream().anyMatch(fields::containsKey)
                || !mac && MACOS_BLOCKS.stream().anyMatch(fields::containsKey)) {
            throw refusal(ErrorCode.UNSUPPORTED_CONTAINMENT, "Backend settings have no route on this host");
        }
        JsonValue sandboxId = fields.get("sandboxId");
        if (sandboxId instanceof JsonValue.StringValue text) {
            int colon = text.value().indexOf(':');
            if (colon >= 0) {
                String prefix = text.value().substring(0, colon);
                if (UNAVAILABLE_PREFIXES.contains(prefix) || !windows && OPTIONAL_WINDOWS_PREFIXES.contains(prefix)) {
                    throw refusal(ErrorCode.UNSUPPORTED_CONTAINMENT,
                            "The sandbox identifier selects a route outside the local SDK scope");
                }
            }
        }
        if (!mac && !windows && fields.containsKey("ui")) {
            throw refusal(ErrorCode.POLICY_VALIDATION,
                    "Linux Bubblewrap and LXC accept but do not enforce UI policy; the SDK refuses execution");
        }
        if ("lxc".equals(backend) && stdio == StdioMode.INHERIT) throw refusal(ErrorCode.UNSUPPORTED_CONTAINMENT,
                "The Linux LXC SDK route does not support inherited stdio");
    }

    /** Creates a capability refusal with a stable Java error category. */
    private static MxcException refusal(ErrorCode code, String safeMessage) {
        return new MxcException(code, safeMessage, Optional.empty(), Optional.empty(), Optional.empty());
    }
}
