package consumer;

import io.github.izuloom.korda.mcp.Block;
import io.github.izuloom.korda.mcp.Identity;
import io.github.izuloom.korda.mcp.Invocation;
import io.github.izuloom.korda.mcp.McpFailure;
import io.github.izuloom.korda.mcp.McpValidation;
import io.github.izuloom.korda.mcp.Outcome;
import io.github.izuloom.korda.mcp.ToolDef;
import io.github.izuloom.korda.mcp.ToolKey;
import io.github.izuloom.korda.mcp.ToolRequest;
import io.github.izuloom.korda.mcp.ToolResult;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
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

    /** Prevents instantiation of this standalone example program. */
    private McpCoreConsumer() {}

    /**
     * Runs an offline tool invocation with a synthetic host identity and a fixed clock.
     *
     * @param args unused command-line arguments
     * @throws NoSuchAlgorithmException if SHA-256 is unavailable
     * @throws AssertionError if validated echo, refusal or stale-definition handling fails
     */
    public static void main(String[] args) throws NoSuchAlgorithmException {
        Instant now = Instant.parse("2028-01-01T00:00:00Z");
        Identity identity = new Identity("example-domain", "user-1", Set.of("tools:echo"), 1L, now.plusSeconds(60));
        Optional<String> outputSchema = Optional.of(ECHO_SCHEMA);
        ToolKey key = new ToolKey("local-origin", "echo", version(ECHO_SCHEMA, outputSchema));
        ToolDef def = new ToolDef(key, "Bounded echo tool", ECHO_SCHEMA, outputSchema, true);
        McpValidation.definition(def);

        ToolRequest request = new ToolRequest(
                key, "{\"text\":\"ok\"}", "call-example-1", "op-example-1", now.plusSeconds(10));
        Invocation invocation = new Invocation(identity, "req-example-1", "trace-example-1", request);
        ToolResult result = echo(def, invocation, now);
        if (!result.structuredJson().orElseThrow().equals(request.argumentsJson())) {
            throw new AssertionError("Echo changed the authorized JSON");
        }
        if (echo(def, invocation, request.deadline()).outcome() != Outcome.REFUSED) {
            throw new AssertionError("An expired request must not run");
        }

        ToolKey stale = new ToolKey(key.origin(), key.name(), version(ECHO_SCHEMA, Optional.empty()));
        expectRejected(def, new ToolRequest(stale, request.argumentsJson(), "call-2", "op-2", request.deadline()),
                "VERSION");
        expectRejected(def, new ToolRequest(key, "{\"text\":\"toolong\"}", "call-3", "op-3", request.deadline()),
                "BAD_INPUT");
        System.out.println("MCP_CORE_EXAMPLE_OK:" + key.version());
    }

    /**
     * Pins an unversioned tool by framing both exact UTF-8 schema spans in big-endian order.
     *
     * @param input required input schema
     * @param output output schema, empty for the earlier input-only revision
     * @return lowercase SHA-256 of the two length-prefixed spans
     * @throws NoSuchAlgorithmException if SHA-256 is unavailable
     */
    private static String version(String input, Optional<String> output) throws NoSuchAlgorithmException {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        for (String schema : List.of(input, output.orElse(""))) {
            byte[] bytes = schema.getBytes(StandardCharsets.UTF_8);
            digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
            digest.update(bytes);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    /**
     * Checks a local call against the selected definition and the example host's fixed policy.
     *
     * @param def approved echo definition with matching input and output schemas
     * @param invocation host-authenticated identity and exact request
     * @param now dispatch time
     * @return validated structured echo or a refusal without content
     * @throws McpFailure on stale keys, malformed arguments or invalid output
     */
    private static ToolResult echo(ToolDef def, Invocation invocation, Instant now) {
        Identity caller = invocation.identity();
        ToolRequest request = invocation.request();
        if (!caller.scopes().contains("tools:echo") || !now.isBefore(caller.expiresAt())
                || !now.isBefore(request.deadline())) {
            return new ToolResult(Outcome.REFUSED, List.of(), Optional.empty(), Optional.empty());
        }
        McpValidation.arguments(def, request);
        ToolResult result = new ToolResult(Outcome.SUCCESS,
                List.of(new Block("text", "{\"type\":\"text\",\"text\":\"Echo complete\"}")),
                Optional.of(request.argumentsJson()), Optional.empty());
        McpValidation.result(def, result);
        return result;
    }

    /**
     * Checks that invalid requests fail locally with a stable diagnostic before handler entry.
     *
     * @param def current tool definition
     * @param request request expected to be rejected
     * @param code required validation code
     * @throws AssertionError if validation accepts the request or emits the wrong failure
     */
    private static void expectRejected(ToolDef def, ToolRequest request, String code) {
        try {
            McpValidation.arguments(def, request);
            throw new AssertionError("Expected " + code);
        } catch (McpFailure expected) {
            if (!code.equals(expected.code()) || !"local".equals(expected.traceId())) {
                throw new AssertionError("Unexpected failure: " + expected.code());
            }
        }
    }
}
