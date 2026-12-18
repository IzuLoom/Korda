package io.github.izuloom.korda.mcp.device;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.device.Endpoint;
import io.github.izuloom.korda.mcp.Block;
import io.github.izuloom.korda.mcp.Outcome;
import io.github.izuloom.korda.mcp.Progress;
import io.github.izuloom.korda.mcp.ToolDef;
import io.github.izuloom.korda.mcp.ToolKey;
import io.github.izuloom.korda.mcp.device.internal.DeviceInputCodec;
import io.github.izuloom.korda.mcp.device.internal.DeviceMethod;
import io.github.izuloom.korda.mcp.device.internal.DeviceOutputCodec;
import io.github.izuloom.korda.mcp.device.internal.DeviceProgressCodec;
import io.github.izuloom.korda.mcp.device.internal.DispatchDigest;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Verifies all public value record contracts plus MD01, MD03, MD08 and MD13 canonical byte,
 * base64url, eight-field framed digest and 32768/32769 UTF-8 boundary vectors using an independent
 * {@link DataOutputStream} + {@link MessageDigest} fixture encoder.
 */
final class BridgeCodecTest {

    /** Covers MD01: exact 65B input, 122B framed digest, 94B output, and 25B progress goldens. */
    @Test
    void md01MatchesExactInputOutputProgressAndDigestGoldens() throws Exception {
        DeviceInputCodec inCodec = new DeviceInputCodec();
        DeviceOutputCodec outCodec = new DeviceOutputCodec();

        DeviceInput input = new DeviceInput("r1", "v1", "{\"text\":\"ok\"}");
        assertEquals("DeviceInput", input.toString());
        byte[] inBytes = inCodec.encode(input);
        assertEquals(65, inBytes.length);
        assertEquals("0a8569b41ec15ed062431c9680c6242f808ddcdd0b48a5f01c7e84d60338b3a4", DispatchDigest.sha256Hex(inBytes));
        assertEquals(
                "eyJyb3V0ZSI6InIxIiwidmVyc2lvbiI6InYxIiwiYXJndW1lbnRzSnNvbiI6IntcInRleHRcIjpcIm9rXCJ9In0",
                Base64.getUrlEncoder().withoutPadding().encodeToString(inBytes));
        assertEquals(input, inCodec.decode(inBytes));

        // Independent second fixture encoder using DataOutputStream + MessageDigest.
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (DataOutputStream dos = new DataOutputStream(baos)) {
            writeIndependentFramed(dos, "s1");
            writeIndependentFramed(dos, "pc-2");
            writeIndependentFramed(dos, "worker");
            writeIndependentFramed(dos, "i-4");
            writeIndependentFramed(dos, "mcp");
            writeIndependentFramed(dos, "invoke");
            writeIndependentFramed(dos, "1");
            dos.writeInt(inBytes.length);
            dos.write(inBytes);
        }
        byte[] expectedPreimage = baos.toByteArray();
        assertEquals(122, expectedPreimage.length);
        String independentDigest = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(expectedPreimage));
        assertEquals("95f915d75b111bbd58b864da5ee89ca26d208ef6d691dbb59c49e30b101f7142", independentDigest);

        Endpoint target = new Endpoint("pc-2", "worker", "i-4");
        byte[] prodPreimage = DispatchDigest.preimage("s1", target, DeviceMethod.INSTANCE.capability(), inBytes);
        assertArrayEquals(expectedPreimage, prodPreimage);
        assertEquals(independentDigest, DispatchDigest.compute("s1", target, DeviceMethod.INSTANCE.capability(), inBytes));

        // Changing text changes digest.
        byte[] altBytes = inCodec.encode(new DeviceInput("r1", "v1", "{\"text\":\"no\"}"));
        assertFalse(independentDigest.equals(
                DispatchDigest.compute("s1", target, DeviceMethod.INSTANCE.capability(), altBytes)));

        // Output 94-byte golden.
        DeviceOutput output = new DeviceOutput(
                Outcome.SUCCESS,
                List.of(new Block("text", "{\"type\":\"text\",\"text\":\"ok\"}")),
                Optional.empty(),
                Optional.empty());
        assertEquals("DeviceOutput", output.toString());
        byte[] outBytes = outCodec.encode(output);
        assertEquals(94, outBytes.length);
        assertEquals("c6caf81e80f4a0e61b8dae74e934bf918b541156df56a13e63567eb35267ec67", DispatchDigest.sha256Hex(outBytes));
        assertEquals(
                "eyJvdXRjb21lIjoiU1VDQ0VTUyIsImNvbnRlbnQiOlt7InR5cGUiOiJ0ZXh0IiwianNvbiI6IntcInR5cGVcIjpcInRleHRcIixcInRleHRcIjpcIm9rXCJ9In1dfQ",
                Base64.getUrlEncoder().withoutPadding().encodeToString(outBytes));
        assertEquals(output, outCodec.decode(outBytes));

        // Minimal 34-byte UNKNOWN output.
        byte[] unknownBytes = outCodec.encode(DeviceOutputCodec.MINIMAL_UNKNOWN);
        assertEquals(34, unknownBytes.length);
        assertEquals("{\"outcome\":\"UNKNOWN\",\"content\":[]}", new String(unknownBytes, StandardCharsets.UTF_8));

        // Progress 25-byte golden.
        byte[] progBytes = DeviceProgressCodec.encodePayload(
                new Progress(1L, 2.0d, Optional.of(5.0d), Optional.of("dropped-message"))).orElseThrow();
        assertEquals(25, progBytes.length);
        assertEquals("7d6ff68a4a4cc33c54d4bf8f82d0359d910cefb7b8d420b24b1863fd77ea194b", DispatchDigest.sha256Hex(progBytes));
        assertEquals("eyJ2YWx1ZSI6IjIiLCJ0b3RhbCI6IjUifQ",
                Base64.getUrlEncoder().withoutPadding().encodeToString(progBytes));
        Progress decodedProg = DeviceProgressCodec.decodePayload(3L, progBytes);
        assertEquals(3L, decodedProg.sequence());
        assertEquals(2.0d, decodedProg.value());
        assertEquals(Optional.of(5.0d), decodedProg.total());
        assertTrue(decodedProg.message().isEmpty());
    }

    /** Covers MD13: exact 32768-byte / 43691-char boundary, U+00E9 32769-byte rejection, and envelope budget. */
    @Test
    void md13Exact32768BoundaryAndEnvelopeBudget() {
        DeviceInputCodec inCodec = new DeviceInputCodec();
        DeviceOutputCodec outCodec = new DeviceOutputCodec();

        // Input: 32705 'a's -> exactly 32768 bytes, 43691 base64url chars.
        String maxInText = "a".repeat(32_705);
        byte[] maxIn = inCodec.encode(new DeviceInput("r1", "v1", "{\"text\":\"" + maxInText + "\"}"));
        assertEquals(32_768, maxIn.length);
        assertEquals(43_691, Base64.getUrlEncoder().withoutPadding().encodeToString(maxIn).length());
        assertEquals("382dbefd5d711207611dcf1804c8cf237573e3d5b4a1e73a7f34a8e7575a8e7a", DispatchDigest.sha256Hex(maxIn));

        // Replacing final 'a' with U+00E9 yields 32769 UTF-8 bytes despite identical char count -> REJECTED!
        String overInText = "a".repeat(32_704) + "\u00E9";
        assertThrows(IllegalArgumentException.class,
                () -> inCodec.encode(new DeviceInput("r1", "v1", "{\"text\":\"" + overInText + "\"}")));

        // Output: 32676 'a's -> exactly 32768 bytes, 43691 base64url chars.
        String maxOutText = "a".repeat(32_676);
        byte[] maxOut = outCodec.encode(new DeviceOutput(
                Outcome.SUCCESS,
                List.of(new Block("text", "{\"type\":\"text\",\"text\":\"" + maxOutText + "\"}")),
                Optional.empty(),
                Optional.empty()));
        assertEquals(32_768, maxOut.length);
        assertEquals(43_691, Base64.getUrlEncoder().withoutPadding().encodeToString(maxOut).length());
        assertEquals("9c4e7392e60464b1ffdc4bc4a6787837dd7df789b1cdc89ccac8cd3b5d495764", DispatchDigest.sha256Hex(maxOut));

        // Replacing final 'a' with U+00E9 yields 32769 bytes -> REJECTED!
        String overOutText = "a".repeat(32_675) + "\u00E9";
        assertThrows(IllegalArgumentException.class, () -> outCodec.encode(new DeviceOutput(
                Outcome.SUCCESS,
                List.of(new Block("text", "{\"type\":\"text\",\"text\":\"" + overOutText + "\"}")),
                Optional.empty(),
                Optional.empty())));

        // Negotiated envelope boundary H + 43691 accepted vs H + 43690 rejected.
        int headerBytes = 250;
        assertTrue(DeviceInputCodec.fitsNegotiatedEnvelope(headerBytes, 32_768, headerBytes + 43_691));
        assertFalse(DeviceInputCodec.fitsNegotiatedEnvelope(headerBytes, 32_768, headerBytes + 43_690));
    }

    /** Covers MD03, MD08 and public value validation: reordered keys, duplicates, lone surrogates, nulls, trailing root. */
    @Test
    void md03AndMd08StrictMalformedRejectionsAndValueContracts() {
        DeviceInputCodec inCodec = new DeviceInputCodec();
        DeviceOutputCodec outCodec = new DeviceOutputCodec();

        // Reordered keys rejected.
        assertThrows(IllegalArgumentException.class, () -> inCodec.decode(
                "{\"version\":\"v1\",\"route\":\"r1\",\"argumentsJson\":\"{\\\"text\\\":\\\"ok\\\"}\"}"
                        .getBytes(StandardCharsets.UTF_8)));
        // Extra member rejected.
        assertThrows(IllegalArgumentException.class, () -> inCodec.decode(
                "{\"route\":\"r1\",\"version\":\"v1\",\"argumentsJson\":\"{\\\"text\\\":\\\"ok\\\"}\",\"extra\":\"x\"}"
                        .getBytes(StandardCharsets.UTF_8)));
        // Escaped lone high surrogate rejected.
        assertThrows(IllegalArgumentException.class, () -> inCodec.decode(
                "{\"route\":\"r1\",\"version\":\"v1\",\"argumentsJson\":\"{\\\"text\\\":\\\"\\ud83d\\\"}\"}"
                        .getBytes(StandardCharsets.UTF_8)));
        // Trailing root rejected.
        assertThrows(IllegalArgumentException.class, () -> inCodec.decode(
                "{\"route\":\"r1\",\"version\":\"v1\",\"argumentsJson\":\"{\\\"text\\\":\\\"ok\\\"}\"}{}"
                        .getBytes(StandardCharsets.UTF_8)));
        // Duplicate inner JSON key rejected.
        assertThrows(IllegalArgumentException.class, () -> inCodec.encode(
                new DeviceInput("r1", "v1", "{\"text\":\"a\",\"text\":\"b\"}")));
        // Null inner value rejected.
        assertThrows(IllegalArgumentException.class, () -> inCodec.encode(
                new DeviceInput("r1", "v1", "{\"text\":null}")));

        // Output with 65 blocks rejected.
        List<Block> blocks65 = java.util.Collections.nCopies(65, new Block("text", "{\"type\":\"text\",\"text\":\"x\"}"));
        assertThrows(IllegalArgumentException.class,
                () -> new DeviceOutput(Outcome.SUCCESS, blocks65, Optional.empty(), Optional.empty()));
        // Reordered optional fields (receiptId before structuredJson) rejected.
        assertThrows(IllegalArgumentException.class, () -> outCodec.decode(
                "{\"outcome\":\"SUCCESS\",\"content\":[],\"receiptId\":\"r1\",\"structuredJson\":\"{}\"}"
                        .getBytes(StandardCharsets.UTF_8)));

        // DeviceRoute and DeviceGrant contracts.
        ToolDef def = new ToolDef(new ToolKey("o", "n", "v1"), "d",
                "{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}", Optional.empty(), true);
        Endpoint ep = new Endpoint("pc-2", "worker", "i-4");
        DeviceRoute route = new DeviceRoute("r_1-a", def, ep);
        assertEquals("DeviceRoute", route.toString());
        assertThrows(IllegalArgumentException.class, () -> new DeviceRoute("", def, ep));
        assertThrows(IllegalArgumentException.class, () -> new DeviceRoute("a".repeat(65), def, ep));
        assertThrows(IllegalArgumentException.class, () -> new DeviceRoute("bad/route", def, ep));

        DeviceGrant grant = new DeviceGrant("g9", Instant.ofEpochMilli(1_800_000_010_000L));
        assertEquals("DeviceGrant", grant.toString());
        assertThrows(NullPointerException.class, () -> new DeviceGrant(null, Instant.now()));
        assertThrows(IllegalArgumentException.class, () -> new DeviceGrant("bad/grant", Instant.now()));
    }

    /** Covers MB01: verifies locked Jackson Core 3.2.1 parity and absence of Boot/SDK/connector/MXC classes. */
    @Test
    void mb01Jackson321ParityAndZeroForbiddenDeps() {
        assertEquals("3.2.1", tools.jackson.core.json.PackageVersion.VERSION.toString());
        for (String forbidden : List.of(
                "org.springframework.boot.SpringApplication",
                "io.github.izuloom.korda.device.jdk.DeviceConnector",
                "io.github.izuloom.korda.device.spring.DeviceGateway",
                "io.modelcontextprotocol.spec.McpSchema")) {
            assertThrows(ClassNotFoundException.class, () -> Class.forName(forbidden));
        }
        DeviceInput in = new DeviceInput("r1", "a1", "{\"x\":1}");
        byte[] encoded = McpDeviceBridge.method().inputCodec().encode(in);
        DeviceInput decoded = McpDeviceBridge.method().inputCodec().decode(encoded);
        assertEquals(in, decoded);
        assertArrayEquals(encoded, new DeviceInputCodec().encode(decoded));
    }

    /** Writes a 4-byte unsigned big-endian length-prefixed UTF-8 string using DataOutputStream. */
    private static void writeIndependentFramed(DataOutputStream dos, String text) throws Exception {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        dos.writeInt(bytes.length);
        dos.write(bytes);
    }
}
