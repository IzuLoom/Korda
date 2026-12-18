package io.github.izuloom.korda.mcp.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpAsyncResponse;
import io.modelcontextprotocol.modern.server.McpServer;
import io.modelcontextprotocol.modern.server.feature.McpAsyncTool;
import io.modelcontextprotocol.modern.server.feature.McpAsyncToolRepository;
import io.modelcontextprotocol.modern.server.feature.ToolsFeature;
import io.modelcontextprotocol.modern.server.feature.ToolsPage;
import io.modelcontextprotocol.modern.server.transport.StdioMcpTransport;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;

/**
 * E3 golden transcript verification for modern MCP ({@code 2026-07-28}) verifying the exact byte
 * lengths and SHA-256 digests of {@code mcp/protocol/echo.jsonl} and replaying against the pinned
 * SDK 2.2.1 modern server.
 */
class ModernTranscriptTest {
    private static final String ECHO_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\",\"maxLength\":4}},"
                    + "\"required\":[\"text\"],\"additionalProperties\":false}";

    private static final int[] EXPECTED_BYTES = {213, 198, 150, 67, 100, 94};
    private static final String[] EXPECTED_SHA = {
            "cbb739b78f4bf761c111eafaf107746915ffa2326152a87af87d465327ac3bea",
            "a6c3180bf4eefd1b51d6ef58cc550dac801e4691d647b1e9a80df6f00c5dbc27",
            "ebe18b73d06a6be074b9fa1d96421a1d99eefeef9fd8d7dfedfb5d9fa114fed3",
            "450e643eb7e4b12bdbc1751b4260b4d00fff686b36f67d6bbea0b22c897bed56",
            "b733e765f377fb7513d2e15d1149b3a3be689ed28e9e27ad81c1b90682319f68",
            "7318480eed2926411d3c8d188521563cf9850413954f7e6763d862c806569d14"
    };

    /** Verifies all six lines of echo.jsonl match exact Design byte lengths and SHA-256 hashes, then replays modern line 1. */
    @Test
    void goldenEchoTranscriptHashesAndModernSdkReplay() throws Exception {
        List<String> lines = loadTranscriptLines();
        assertEquals(6, lines.size());
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        for (int i = 0; i < 6; i++) {
            byte[] withLf = (lines.get(i) + "\n").getBytes(StandardCharsets.UTF_8);
            assertEquals(EXPECTED_BYTES[i], withLf.length, "Line " + (i + 1) + " byte count");
            assertEquals(EXPECTED_SHA[i], HexFormat.of().formatHex(sha.digest(withLf)),
                    "Line " + (i + 1) + " SHA-256");
        }

        McpJsonMapper mapper = McpJsonDefaults.getMapper();
        McpSchema.Tool echoTool = McpSchema.Tool.builder("echo", mapper, ECHO_SCHEMA)
                .description("Echo")
                .build();
        AtomicInteger invokes = new AtomicInteger();
        McpAsyncTool tool = McpAsyncTool.of(echoTool, (ctx, req) -> {
            invokes.incrementAndGet();
            String text = req.arguments() != null ? String.valueOf(req.arguments().get("text")) : "";
            return Mono.just(McpAsyncResponse.result(McpSchema.CallToolResult.builder()
                    .content(List.of(McpSchema.TextContent.builder(text).build()))
                    .isError(false)
                    .build()));
        });
        McpAsyncToolRepository repo = new McpAsyncToolRepository() {
            /** Lists echo tool with private scope and zero TTL. */
            @Override
            public Mono<ToolsPage> list(io.modelcontextprotocol.modern.server.McpRequestContext ctx, String cursor) {
                return Mono.just(new ToolsPage(List.of(echoTool), null, 0L, McpSchema.CacheScope.PRIVATE));
            }

            /** Finds echo tool. */
            @Override
            public Mono<McpAsyncTool> find(io.modelcontextprotocol.modern.server.McpRequestContext ctx, String name) {
                return "echo".equals(name) ? Mono.just(tool) : Mono.empty();
            }
        };
        McpServer server = McpServer.builder()
                .serverInfo(McpSchema.Implementation.builder("fixture", "1").build())
                .supportedVersions(List.of("2026-07-28"))
                .jsonMapper(mapper)
                .feature(ToolsFeature.ofAsync(repo))
                .build();

        PipedInputStream c2sIn = new PipedInputStream(65_536);
        PipedOutputStream c2sOut = new PipedOutputStream(c2sIn);
        PipedInputStream s2cIn = new PipedInputStream(65_536);
        PipedOutputStream s2cOut = new PipedOutputStream(s2cIn);

        StdioMcpTransport transport = new StdioMcpTransport(server, mapper, c2sIn, s2cOut, 1_048_576);
        Disposable sub = transport.start().subscribe();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(s2cIn, StandardCharsets.UTF_8))) {
            // Replay line 1 (string ID "7" valid echo call).
            c2sOut.write((lines.get(0) + "\n").getBytes(StandardCharsets.UTF_8));
            c2sOut.flush();
            String resp = br.readLine();
            assertNotNull(resp);
            assertTrue(resp.contains("\"id\":\"7\"") && resp.contains("\"text\":\"ok\""));
            assertEquals(1, invokes.get());

            // Replay integer ID 0 tools/list.
            String listReq = "{\"jsonrpc\":\"2.0\",\"id\":0,\"method\":\"tools/list\","
                    + "\"params\":{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\","
                    + "\"io.modelcontextprotocol/clientCapabilities\":{}}}}\n";
            c2sOut.write(listReq.getBytes(StandardCharsets.UTF_8));
            c2sOut.flush();
            String listResp = br.readLine();
            assertNotNull(listResp);
            assertTrue(listResp.contains("\"id\":0") && listResp.contains("\"name\":\"echo\""));
        } finally {
            c2sOut.close();
            sub.dispose();
            transport.closeGracefully().block(Duration.ofSeconds(2));
        }
    }

    /** Loads all lines from {@code mcp/protocol/echo.jsonl}. */
    private static List<String> loadTranscriptLines() throws Exception {
        try (InputStream in = ModernTranscriptTest.class.getResourceAsStream("/mcp/protocol/echo.jsonl")) {
            assertNotNull(in, "Missing /mcp/protocol/echo.jsonl");
            try (BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                List<String> lines = new ArrayList<>();
                String line;
                while ((line = br.readLine()) != null) {
                    lines.add(line);
                }
                return lines;
            }
        }
    }
}
