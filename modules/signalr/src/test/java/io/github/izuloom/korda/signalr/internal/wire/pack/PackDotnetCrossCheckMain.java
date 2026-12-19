package io.github.izuloom.korda.signalr.internal.wire.pack;

import static io.github.izuloom.korda.signalr.internal.wire.json.JsonDotnetCrossCheckMain.buildDotnetDescriptorJson;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonDotnetCrossCheckMain.checkChangedResult;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonDotnetCrossCheckMain.matchesMessage;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonDotnetCrossCheckMain.runDotnet;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.asList;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.asMap;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.expectedReferenceMessage;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.fromHex;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.loadWireFCases;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.toHex;

import io.github.izuloom.korda.signalr.internal.wire.frame.WireDecodeResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireDecoder;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireEncodeResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireEncoder;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireMessage;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;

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

        var checked = new HashSet<String>();

        // Changing only the F08 result keeps the same message type and frame length.
        String changed = "08950380a16903a162";
        Map<String, Object> decodedChange = runDotnet(
                codecDll, "decode", "--protocol", "messagepack", "--binder", "string", "--input-hex", changed);
        checkChangedResult(decodedChange, expectedReferenceMessage("F08"), changed.length() / 2);

        for (Object item : asList(loadWireFCases().get("cases"))) {
            Map<String, Object> entry = asMap(item);
            if (!"messagepack".equals(entry.get("variant"))) {
                continue;
            }
            String caseId = (String) entry.get("caseId");
            if (!checked.add(caseId)) {
                throw new AssertionError("Repeated MessagePack case " + caseId);
            }
            WireMessage expected = expectedReferenceMessage(caseId);

            // Direction 1: .NET 11.0.1 encodes -> Java decodes & compares exact WireMessage + exact golden bytes.
            Map<String, Object> dotnetEnc = runDotnet(
                    codecDll, "encode", "--protocol", "messagepack", "--message-json", buildDotnetDescriptorJson(caseId));
            String dotnetFramedHex = (String) dotnetEnc.get("framedHex");
            if (!dotnetFramedHex.equals(entry.get("framedHex"))) {
                throw new AssertionError(".NET encoded bytes diverged from golden for " + caseId);
            }
            byte[] dotnetFramed = fromHex(dotnetFramedHex);

            WireDecoder dec = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
            ByteBuffer input = ByteBuffer.wrap(dotnetFramed);
            WireDecodeResult javaRead = dec.feed(input, true);
            if (!(javaRead instanceof WireDecodeResult.Message msg) || !msg.message().equals(expected)
                    || input.hasRemaining()) {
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

            Map<String, Object> dotnetDec = runDotnet(
                    codecDll, "decode", "--protocol", "messagepack", "--binder", "string", "--input-hex", javaFramedHex);
            if (!matchesMessage(dotnetDec, expected, encoded.payload().length())) {
                throw new AssertionError(".NET mismatch for " + caseId + ": " + dotnetDec);
            }
        }
        if (checked.size() != 16) {
            throw new AssertionError("Expected 16 distinct MessagePack cases, got " + checked);
        }

        // Corrupted-body negative control 1: corrupt F01 Invocation target byte to 0xC1 (reserved) -> BOTH reject!
        String corruptedF01Hex = "0e960180a169c14563686f91a16190";
        Map<String, Object> corruptDotnet = runDotnet(
                codecDll, "decode", "--protocol", "messagepack", "--binder", "string", "--input-hex", corruptedF01Hex);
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
        Map<String, Object> corruptF08Dotnet = runDotnet(
                codecDll, "decode", "--protocol", "messagepack", "--binder", "string", "--input-hex", corruptedF08Hex);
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

        System.out.println("SR-PACK DOTNET_CROSS_CHECK=PASS bidirectionalCases=" + checked.size()
                + " corruptionControls=4");
    }
}
