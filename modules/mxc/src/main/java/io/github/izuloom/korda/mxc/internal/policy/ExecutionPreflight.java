package io.github.izuloom.korda.mxc.internal.policy;

import io.github.izuloom.korda.mxc.ErrorCode;
import io.github.izuloom.korda.mxc.MxcException;
import io.github.izuloom.korda.mxc.StdioMode;
import io.github.izuloom.korda.mxc.config.JsonValue;
import io.github.izuloom.korda.mxc.internal.platform.JsonFields;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Local Linux scope gate after exact structural and expected-phase validation. */
public final class ExecutionPreflight {
    private static final Set<String> LOCAL = Set.of("process", "bubblewrap", "lxc");
    private static final Set<String> EXCLUDED_PREFIXES = Set.of("iso", "microvm", "wsb", "wslc", "w365");
    private static final Set<String> EXCLUDED_BLOCKS = Set.of("appContainer", "macos_sandbox", "processContainer",
            "seatbelt", "wslc", "hyperlight", "microvm", "windowsSandbox", "isolationSession", "w365Agents");
    private ExecutionPreflight() {}

    public static void check(JsonValue.ObjectValue request, StdioMode stdio) {
        Map<String, JsonValue> fields = request.values();
        JsonValue containment = fields.get("containment");
        String backend = containment == null ? "process" : JsonFields.string(containment);
        if (!LOCAL.contains(backend)) throw refusal(ErrorCode.UNSUPPORTED_CONTAINMENT,
                "The requested containment has no local Linux SDK route");
        for (String block : EXCLUDED_BLOCKS) {
            if (fields.containsKey(block)) throw refusal(ErrorCode.UNSUPPORTED_CONTAINMENT,
                    "The request contains backend settings outside the local Linux SDK scope");
        }
        JsonValue sandboxId = fields.get("sandboxId");
        if (sandboxId instanceof JsonValue.StringValue text) {
            int colon = text.value().indexOf(':');
            if (colon >= 0 && EXCLUDED_PREFIXES.contains(text.value().substring(0, colon))) throw refusal(ErrorCode.UNSUPPORTED_CONTAINMENT,
                    "The sandbox identifier selects a route outside the local Linux SDK scope");
        }
        if (fields.containsKey("ui")) {
            throw refusal(ErrorCode.POLICY_VALIDATION,
                    "Linux Bubblewrap and LXC accept but do not enforce UI policy; the SDK refuses execution");
        }
        if ("lxc".equals(backend) && stdio == StdioMode.INHERIT) throw refusal(ErrorCode.UNSUPPORTED_CONTAINMENT,
                "The Linux LXC SDK route does not support inherited stdio");
    }

    private static MxcException refusal(ErrorCode code, String safeMessage) {
        return new MxcException(code, safeMessage, Optional.empty(), Optional.empty(), Optional.empty());
    }
}
