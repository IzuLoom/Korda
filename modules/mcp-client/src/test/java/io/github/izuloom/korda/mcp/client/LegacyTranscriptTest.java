package io.github.izuloom.korda.mcp.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.server.McpAsyncServer;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;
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
import reactor.core.publisher.Mono;

/**
 * E3 golden transcript verification for legacy MCP ({@code 2025-11-25}) verifying the exact byte
 * lengths and SHA-256 digests of {@code mcp/protocol/echo.jsonl} and replaying lines 3-5 against
 * the pinned SDK 2.2.1 legacy server.
 */
class LegacyTranscriptTest {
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

    /** Verifies legacy transcript lines 3, 4, 5 replay cleanly against the pinned SDK 2.2.1 legacy server. */
    @Test
    void legacyGoldenTranscriptReplayAgainstPinnedSdkServer() throws Exception {
        List<String> lines = loadTranscriptLines();
        assertEquals(6, lines.size());
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        for (int i = 0; i < 6; i++) {
            byte[] withLf = (lines.get(i) + "\n").getBytes(StandardCharsets.UTF_8);
            assertEquals(EXPECTED_BYTES[i], withLf.length);
            assertEquals(EXPECTED_SHA[i], HexFormat.of().formatHex(sha.digest(withLf)));
        }

        McpJsonMapper mapper = McpJsonDefaults.getMapper();
        PipedInputStream c2sIn = new PipedInputStream(65_536);
        PipedOutputStream c2sOut = new PipedOutputStream(c2sIn);
        PipedInputStream s2cIn = new PipedInputStream(65_536);
        PipedOutputStream s2cOut = new PipedOutputStream(s2cIn);

        StdioServerTransportProvider provider = new StdioServerTransportProvider(mapper, c2sIn, s2cOut, 1_048_576);
        McpSchema.Tool echoTool = McpSchema.Tool.builder("echo", mapper, ECHO_SCHEMA)
                .description("Echo")
                .build();
        AtomicInteger invokes = new AtomicInteger();
        McpAsyncServer server = McpServer.async(provider)
                .serverInfo("fixture", "1")
                .capabilities(McpSchema.ServerCapabilities.builder().tools(false).build())
                .validateToolInputs(true)
                .toolCall(echoTool, (exchange, req) -> {
                    invokes.incrementAndGet();
                    String text = req.arguments() != null ? String.valueOf(req.arguments().get("text")) : "";
                    return Mono.just(McpSchema.CallToolResult.builder()
                            .addTextContent(text)
                            .isError(false)
                            .build());
                })
                .build();

        try (BufferedReader br = new BufferedReader(new InputStreamReader(s2cIn, StandardCharsets.UTF_8))) {
            // Line 3: initialize (ID 1).
            c2sOut.write((lines.get(2) + "\n").getBytes(StandardCharsets.UTF_8));
            c2sOut.flush();
            String initResp = br.readLine();
            assertNotNull(initResp);
            assertTrue(initResp.contains("\"protocolVersion\":\"2025-11-25\""));
            assertTrue(initResp.contains("\"name\":\"fixture\"") && initResp.contains("\"version\":\"1\""));

            // Line 4: notifications/initialized (no reply).
            c2sOut.write((lines.get(3) + "\n").getBytes(StandardCharsets.UTF_8));
            c2sOut.flush();

            // Line 5: tools/call string ID "7".
            c2sOut.write((lines.get(4) + "\n").getBytes(StandardCharsets.UTF_8));
            c2sOut.flush();
            String callResp = br.readLine();
            assertNotNull(callResp);
            assertTrue(callResp.contains("\"id\":\"7\"") && callResp.contains("\"text\":\"ok\""));
            assertEquals(1, invokes.get());
        } finally {
            c2sOut.close();
            server.closeGracefully().block(Duration.ofSeconds(2));
        }
    }

    /** Loads all lines from {@code mcp/protocol/echo.jsonl}. */
    private static List<String> loadTranscriptLines() throws Exception {
        try (InputStream in = LegacyTranscriptTest.class.getResourceAsStream("/mcp/protocol/echo.jsonl")) {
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
