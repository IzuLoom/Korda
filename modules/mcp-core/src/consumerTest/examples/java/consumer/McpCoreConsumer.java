package consumer;

import io.github.izuloom.korda.mcp.Block;
import io.github.izuloom.korda.mcp.CancelStatus;
import io.github.izuloom.korda.mcp.Decision;
import io.github.izuloom.korda.mcp.Identity;
import io.github.izuloom.korda.mcp.Invocation;
import io.github.izuloom.korda.mcp.McpFailure;
import io.github.izuloom.korda.mcp.McpValidation;
import io.github.izuloom.korda.mcp.Outcome;
import io.github.izuloom.korda.mcp.Page;
import io.github.izuloom.korda.mcp.Profile;
import io.github.izuloom.korda.mcp.ToolDef;
import io.github.izuloom.korda.mcp.ToolKey;
import io.github.izuloom.korda.mcp.ToolRequest;
import io.github.izuloom.korda.mcp.ToolResult;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Standalone usage example compiled and executed against the sealed {@code mcp-core} artifact by
 * {@code :mcp-core:checkExamples}.
 */
public final class McpCoreConsumer {
    private static final String ECHO_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\",\"maxLength\":4}},"
                    + "\"required\":[\"text\"],\"additionalProperties\":false}";
    private static final String ECHO_VERSION =
            "5bf0ba72773bd5e1403e1a2d68e233b249ee2c26191605f1477727621f2c3115";

    /** Prevents instantiation of this standalone example program. */
    private McpCoreConsumer() {}

    /**
     * Runs an end-to-end offline validation walkthrough for a pinned echo tool.
     *
     * @param args unused command-line arguments
     */
    public static void main(String[] args) {
        Identity identity = new Identity("example-domain", "user-1", Set.of("tools:echo"), 1L,
                Instant.parse("2028-01-01T00:00:00Z"));
        ToolKey key = new ToolKey("local-origin", "echo", ECHO_VERSION);
        ToolDef def = new ToolDef(key, "Bounded echo tool", ECHO_SCHEMA, Optional.of(ECHO_SCHEMA), true);
        McpValidation.definition(def);

        ToolRequest request = new ToolRequest(
                key, "{\"text\":\"ok\"}", "call-example-1", "op-example-1", Instant.parse("2028-01-01T00:00:00Z"));
        McpValidation.arguments(def, request);

        Invocation invocation = new Invocation(identity, "req-example-1", "trace-example-1", request);
        Page<ToolDef> page = new Page<>(List.of(def), Optional.empty());
        ToolResult result = new ToolResult(
                Outcome.SUCCESS,
                List.of(new Block("text", "{\"type\":\"text\",\"text\":\"ok\"}")),
                Optional.of("{\"text\":\"ok\"}"),
                Optional.of("receipt-example-1"));
        McpValidation.result(def, result);

        if (page.items().size() != 1
                || !"Invocation".equals(invocation.toString())
                || Profile.MODERN_20260728.ordinal() != 0
                || Decision.ALLOW == Decision.DENY
                || CancelStatus.REQUESTED == CancelStatus.ALREADY_TERMINAL) {
            throw new AssertionError("Example contract invariant violated");
        }

        try {
            McpValidation.arguments(def, new ToolRequest(
                    key, "{\"text\":\"toolong\"}", "call-example-2", "op-example-2",
                    Instant.parse("2028-01-01T00:00:00Z")));
            throw new AssertionError("Expected BAD_INPUT failure");
        } catch (McpFailure expected) {
            if (!"BAD_INPUT".equals(expected.code()) || !"local".equals(expected.traceId())) {
                throw new AssertionError("Unexpected failure: " + expected.code());
            }
        }
        System.out.println("MCP_CORE_EXAMPLE_OK:" + ECHO_VERSION);
    }
}
