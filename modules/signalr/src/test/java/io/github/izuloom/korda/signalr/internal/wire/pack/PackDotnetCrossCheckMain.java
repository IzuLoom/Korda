package io.github.izuloom.korda.signalr.internal.wire.pack;

import static io.github.izuloom.korda.signalr.internal.wire.json.JsonDotnetCrossCheckMain.matchesMessage;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.asMap;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.expectedReferenceMessage;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.fromHex;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.parseVectorJson;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.toHex;

import io.github.izuloom.korda.signalr.internal.wire.frame.WireDecodeResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireDecoder;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireEncodeResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireEncoder;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireMessage;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Live bidirectional cross-reader verification CLI driving Java {@link MessagePackBodyCodec} against the pinned
 * Microsoft {@code .NET 11.0.1} {@code tests/signalr/dotnet/Codec} binary (both directions plus corrupted-body
 * negative controls).
 */
public final class PackDotnetCrossCheckMain {

    /**
     * Prevents instantiation of this CLI entry point.
     */
    private PackDotnetCrossCheckMain() {}

    /**
     * Runs live bidirectional MessagePack cross-checks against the built {@code Codec} assembly for F01 through F16
     * and executes corrupted-body negative controls proving both readers catch tampering.
     *
     * @param args {@code args[0]} is the path to the built {@code Codec.dll}
     * @throws Exception if any cross-check assertion or subprocess invocation fails
     */
    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            throw new IllegalArgumentException("Usage: PackDotnetCrossCheckMain <path-to-Codec.dll>");
        }
        Path codecDll = Path.of(args[0]).toAbsolutePath();
        MessagePackBodyCodec codec = MessagePackBodyCodec.instance();

        Map<String, String> descriptors = buildReferenceDescriptors();
        int bidirectionalPassed = 0;

        // Changing only the F08 result keeps the same message type and frame length.
        String changed = "08950380a16903a162";
        Map<String, Object> decodedChange = runDotnetCodec(
                codecDll, List.of("decode", "--protocol", "messagepack", "--binder", "string", "--input-hex", changed));
        if (!"b".equals(asMap(decodedChange.get("message")).get("result"))
                || matchesMessage(decodedChange, expectedReferenceMessage("F08"), changed.length() / 2)) {
            throw new AssertionError("The .NET comparison missed a changed MessagePack F08 result");
        }

        for (Map.Entry<String, String> entry : descriptors.entrySet()) {
            String caseId = entry.getKey();
            String jsonDescriptor = entry.getValue();
            WireMessage expected = expectedReferenceMessage(caseId);

            // Direction 1: .NET 11.0.1 encodes -> Java decodes & compares exact WireMessage + exact golden bytes.
            Map<String, Object> dotnetEnc = runDotnetCodec(
                    codecDll, List.of("encode", "--protocol", "messagepack", "--message-json", jsonDescriptor));
            String dotnetFramedHex = (String) dotnetEnc.get("framedHex");
            byte[] dotnetFramed = fromHex(dotnetFramedHex);

            WireDecoder dec = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
            WireDecodeResult javaRead = dec.feed(ByteBuffer.wrap(dotnetFramed), true);
            if (!(javaRead instanceof WireDecodeResult.Message msg) || !msg.message().equals(expected)) {
                throw new AssertionError("Dotnet->Java mismatch for " + caseId + ": " + javaRead);
            }

            // Direction 2: Java encodes -> compare exact bytes against .NET AND feed Java bytes to .NET decoder.
            WireEncodeResult javaEnc = WireEncoder.encode(codec, expected);
            if (!(javaEnc instanceof WireEncodeResult.Encoded encoded)) {
                throw new AssertionError("Java encode failed for " + caseId + ": " + javaEnc);
            }
            String javaFramedHex = toHex(encoded.payload().toByteArray());
            if (!javaFramedHex.equals(dotnetFramedHex)) {
                throw new AssertionError(
                        "Byte mismatch for " + caseId + ": java=" + javaFramedHex + " dotnet=" + dotnetFramedHex);
            }

            Map<String, Object> dotnetDec = runDotnetCodec(
                    codecDll,
                    List.of("decode", "--protocol", "messagepack", "--binder", "string", "--input-hex", javaFramedHex));
            if (!matchesMessage(dotnetDec, expected, encoded.payload().length())) {
                throw new AssertionError(".NET mismatch for " + caseId + ": " + dotnetDec);
            }
            bidirectionalPassed++;
        }

        // Corrupted-body negative control 1: corrupt F01 Invocation target byte to 0xC1 (reserved) -> BOTH reject!
        String corruptedF01Hex = "0e960180a169c14563686f91a16190";
        Map<String, Object> corruptDotnet = runDotnetCodec(
                codecDll,
                List.of("decode", "--protocol", "messagepack", "--binder", "string", "--input-hex", corruptedF01Hex));
        if (Boolean.TRUE.equals(corruptDotnet.get("parsed")) || corruptDotnet.get("error") == null) {
            throw new AssertionError("Negative control failed: .NET unexpectedly parsed corrupted F01: " + corruptDotnet);
        }
        WireDecoder corruptJavaDec = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
        WireDecodeResult corruptJava = corruptJavaDec.feed(ByteBuffer.wrap(fromHex(corruptedF01Hex)), true);
        if (!(corruptJava instanceof WireDecodeResult.Failure)) {
            throw new AssertionError("Negative control failed: Java unexpectedly parsed corrupted F01: " + corruptJava);
        }

        // Corrupted-body negative control 2: corrupt F08 Completion resultKind from 3 to 4 -> BOTH reject!
        String corruptedF08Hex = "08950380a16904a161";
        Map<String, Object> corruptF08Dotnet = runDotnetCodec(
                codecDll,
                List.of("decode", "--protocol", "messagepack", "--binder", "string", "--input-hex", corruptedF08Hex));
        if (Boolean.TRUE.equals(corruptF08Dotnet.get("parsed")) || corruptF08Dotnet.get("error") == null) {
            throw new AssertionError("Negative control failed: .NET parsed invalid resultKind 4: " + corruptF08Dotnet);
        }
        WireDecoder corruptF08JavaDec = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
        WireDecodeResult corruptF08Java = corruptF08JavaDec.feed(ByteBuffer.wrap(fromHex(corruptedF08Hex)), true);
        if (!(corruptF08Java instanceof WireDecodeResult.Failure)) {
            throw new AssertionError("Negative control failed: Java parsed invalid resultKind 4: " + corruptF08Java);
        }

        // Corrupted-body negative control 3: mutate F01 payload "a" -> "b" -> cross-reader semantic assertion catches it!
        String mutatedF01Hex = "0e960180a169a44563686f91a16290";
        WireDecoder mutatedJavaDec = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
        WireDecodeResult.Message mutatedMsg = (WireDecodeResult.Message) mutatedJavaDec.feed(
                ByteBuffer.wrap(fromHex(mutatedF01Hex)), true);
        if (mutatedMsg.message().equals(expectedReferenceMessage("F01"))) {
            throw new AssertionError("Negative control failed: mutated payload matched F01");
        }

        System.out.println("SR-PACK DOTNET_CROSS_CHECK=PASS bidirectionalCases=" + bidirectionalPassed
                + " corruptionControls=4");
    }

    /**
     * Builds the 16 JSON descriptors accepted by {@code Codec encode} for cases F01 through F16.
     *
     * @return ordered map from case ID to JSON message descriptor
     */
    private static Map<String, String> buildReferenceDescriptors() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("F01", "{\"type\":1,\"invocationId\":\"i\",\"target\":\"Echo\",\"arguments\":[\"a\"]}");
        m.put("F02", "{\"type\":1,\"target\":\"Echo\",\"arguments\":[\"a\"]}");
        m.put("F03", "{\"type\":1,\"headers\":{\"h\":\"v\"},\"invocationId\":\"i\",\"target\":\"Echo\",\"arguments\":[\"a\"],\"streamIds\":[\"u\"]}");
        m.put("F04", "{\"type\":2,\"invocationId\":\"i\",\"item\":\"a\"}");
        m.put("F05", "{\"type\":2,\"invocationId\":\"i\",\"item\":null}");
        m.put("F06", "{\"type\":3,\"invocationId\":\"i\",\"error\":\"E\"}");
        m.put("F07", "{\"type\":3,\"invocationId\":\"i\"}");
        m.put("F08", "{\"type\":3,\"invocationId\":\"i\",\"result\":\"a\"}");
        m.put("F09", "{\"type\":3,\"invocationId\":\"i\",\"result\":null}");
        m.put("F10", "{\"type\":4,\"invocationId\":\"i\",\"target\":\"Echo\",\"arguments\":[\"a\"]}");
        m.put("F11", "{\"type\":5,\"invocationId\":\"i\"}");
        m.put("F12", "{\"type\":6}");
        m.put("F13", "{\"type\":7}");
        m.put("F14", "{\"type\":7,\"error\":\"E\",\"allowReconnect\":true}");
        m.put("F15", "{\"type\":8,\"sequenceId\":1}");
        m.put("F16", "{\"type\":9,\"sequenceId\":1}");
        return m;
    }

    /**
     * Invokes {@code dotnet <Codec.dll> <subcommand...>} and parses its JSON standard output.
     *
     * @param codecDll path to the compiled {@code Codec.dll}
     * @param args CLI arguments passed to {@code Codec.dll}
     * @return parsed JSON object returned by {@code Codec}
     * @throws IOException if invoking {@code dotnet} or parsing output fails
     * @throws InterruptedException if waiting for the process is interrupted
     */
    private static Map<String, Object> runDotnetCodec(Path codecDll, List<String> args)
            throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>();
        cmd.add("dotnet");
        cmd.add(codecDll.toString());
        cmd.addAll(args);

        Process proc = new ProcessBuilder(cmd).start();
        String stdout;
        String stderr;
        try (var out = proc.getInputStream(); var err = proc.getErrorStream()) {
            stdout = new String(out.readAllBytes(), StandardCharsets.UTF_8).trim();
            stderr = new String(err.readAllBytes(), StandardCharsets.UTF_8).trim();
        }
        if (!proc.waitFor(30, TimeUnit.SECONDS)) {
            proc.destroyForcibly();
            throw new IllegalStateException("dotnet Codec timed out");
        }
        if (proc.exitValue() != 0) {
            throw new IllegalStateException("dotnet Codec exited " + proc.exitValue() + ": " + stderr);
        }
        return asMap(parseVectorJson(stdout));
    }
}
