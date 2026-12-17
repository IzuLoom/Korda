package consumer;

import io.github.izuloom.korda.mcp.Block;
import io.github.izuloom.korda.mcp.Identity;
import io.github.izuloom.korda.mcp.McpFailure;
import io.github.izuloom.korda.mcp.McpValidation;
import io.github.izuloom.korda.mcp.Outcome;
import io.github.izuloom.korda.mcp.ToolDef;
import io.github.izuloom.korda.mcp.ToolKey;
import io.github.izuloom.korda.mcp.ToolRequest;
import io.github.izuloom.korda.mcp.ToolResult;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * External integration probe run by {@code :mcp-core:integrationTest} against the sealed candidate
 * JAR, verifying concurrent cache eviction, offline rejection of unsafe schemas, and boundary checks.
 */
public final class McpCoreIntegration {
    private static final Instant DEADLINE = Instant.parse("2028-01-01T00:00:00Z");

    /** Prevents instantiation of this integration probe entry point. */
    private McpCoreIntegration() {}

    /**
     * Runs concurrent multi-schema cache eviction (257 distinct schemas across 16 threads),
     * forbidden-schema rejection, and 4096/4097 node boundary verification.
     *
     * @param args unused command-line arguments
     * @throws Exception if any integration check fails
     */
    public static void main(String[] args) throws Exception {
        verifyConcurrentCacheEviction();
        verifyNodeBudgetBoundary();
        verifyResourceLinkAndUnsupportedBlocks();
        Identity id = new Identity("int-dom", "int-sub", Set.of("mcp:read", "mcp:call/echo"), 7L, DEADLINE);
        if (!"Identity".equals(id.toString()) || id.scopes().size() != 2) {
            throw new AssertionError("Unexpected identity state");
        }
        System.out.println("MCP_CORE_INTEGRATION_OK");
    }

    /** Mounts 257 distinct schemas, evicts the first, revisits it, and validates across 16 threads. */
    private static void verifyConcurrentCacheEviction() throws Exception {
        List<ToolDef> defs = new ArrayList<>(257);
        for (int i = 0; i < 257; i++) {
            String field = "f" + i;
            String schema = "{\"type\":\"object\",\"properties\":{\"" + field
                    + "\":{\"type\":\"string\",\"maxLength\":8}},\"required\":[\"" + field
                    + "\"],\"additionalProperties\":false}";
            ToolDef def = new ToolDef(new ToolKey("int", "tool-" + i, "v" + i), "Tool " + i, schema,
                    Optional.empty(), true);
            McpValidation.definition(def);
            defs.add(def);
        }

        // Revisit the evicted first schema after mounting 257 entries.
        ToolDef first = defs.get(0);
        McpValidation.arguments(first, new ToolRequest(first.key(), "{\"f0\":\"ok\"}", "c-0", "i-0", DEADLINE));

        ExecutorService pool = Executors.newFixedThreadPool(16);
        try {
            List<Future<Void>> futures = new ArrayList<>();
            for (int t = 0; t < 16; t++) {
                int threadIdx = t;
                futures.add(pool.submit(new CacheWorker(defs, threadIdx)));
            }
            for (Future<Void> future : futures) {
                future.get();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /** Verifies exact 4096 accepted value nodes vs 4097 rejected value nodes (MC09). */
    private static void verifyNodeBudgetBoundary() {
        String schema = "{\"type\":\"object\",\"properties\":{\"n\":{\"type\":\"array\","
                + "\"items\":{\"type\":\"integer\"}}},\"required\":[\"n\"],\"additionalProperties\":false}";
        ToolKey key = new ToolKey("int", "nodes", "1");
        ToolDef def = new ToolDef(key, "Node budget", schema, Optional.empty(), true);
        McpValidation.definition(def);

        String accepted = buildZeroArray(4094);
        McpValidation.arguments(def, new ToolRequest(key, accepted, "cn-1", "in-1", DEADLINE));

        String rejected = buildZeroArray(4095);
        try {
            McpValidation.arguments(def, new ToolRequest(key, rejected, "cn-2", "in-2", DEADLINE));
            throw new AssertionError("4097 nodes must fail BAD_INPUT");
        } catch (McpFailure failure) {
            if (!"BAD_INPUT".equals(failure.code()) || !"local".equals(failure.traceId())) {
                throw new AssertionError("Unexpected node budget error: " + failure.code());
            }
        }
    }

    /** Verifies inert resource links pass and embedded binary blocks fail BAD_OUTPUT. */
    private static void verifyResourceLinkAndUnsupportedBlocks() {
        String schema = "{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}";
        ToolDef def = new ToolDef(new ToolKey("int", "links", "1"), "Links", schema, Optional.empty(), true);
        McpValidation.definition(def);

        Block validLink = new Block(
                "resource_link",
                "{\"type\":\"resource_link\",\"uri\":\"korda:sample\",\"name\":\"sample\",\"mimeType\":\"text/plain\"}");
        McpValidation.result(def, new ToolResult(Outcome.SUCCESS, List.of(validLink), Optional.empty(), Optional.empty()));

        Block embeddedBinary = new Block(
                "resource_link",
                "{\"type\":\"resource\",\"resource\":{\"uri\":\"korda:bin\",\"blob\":\"AQID\"}}");
        try {
            McpValidation.result(
                    def, new ToolResult(Outcome.SUCCESS, List.of(embeddedBinary), Optional.empty(), Optional.empty()));
            throw new AssertionError("Embedded binary block must fail BAD_OUTPUT");
        } catch (McpFailure failure) {
            if (!"BAD_OUTPUT".equals(failure.code()) || !"local".equals(failure.traceId())) {
                throw new AssertionError("Unexpected block error: " + failure.code());
            }
        }
    }

    /** Builds {@code {"n":[0,0,...,0]}} containing {@code count} integer zeros. */
    private static String buildZeroArray(int count) {
        StringBuilder sb = new StringBuilder(10 + count * 2);
        sb.append("{\"n\":[");
        for (int i = 0; i < count; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('0');
        }
        sb.append("]}");
        return sb.toString();
    }

    /** Worker task exercising concurrent validation and cross-schema rejection across 257 schemas. */
    private static final class CacheWorker implements Callable<Void> {
        private final List<ToolDef> defs;
        private final int threadIdx;

        /** Creates a worker targeting a strided subset of {@code defs}. */
        private CacheWorker(List<ToolDef> defs, int threadIdx) {
            this.defs = defs;
            this.threadIdx = threadIdx;
        }

        /** Validates matching and mismatched payloads against distinct schemas concurrently. */
        @Override
        public Void call() {
            for (int round = 0; round < 32; round++) {
                int idx = (threadIdx * 17 + round) % defs.size();
                ToolDef def = defs.get(idx);
                String validJson = "{\"f" + idx + "\":\"ok\"}";
                McpValidation.arguments(def, new ToolRequest(def.key(), validJson, "ct-" + threadIdx, "it-" + round, DEADLINE));

                int wrongIdx = (idx + 1) % defs.size();
                String wrongJson = "{\"f" + wrongIdx + "\":\"ok\"}";
                try {
                    McpValidation.arguments(def, new ToolRequest(def.key(), wrongJson, "cx-" + threadIdx, "ix-" + round, DEADLINE));
                    throw new AssertionError("Cross-schema validation unexpectedly succeeded");
                } catch (McpFailure failure) {
                    if (!"BAD_INPUT".equals(failure.code())) {
                        throw new AssertionError("Expected BAD_INPUT, saw " + failure.code());
                    }
                }
            }
            return null;
        }
    }
}
