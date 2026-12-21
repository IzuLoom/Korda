package io.github.izuloom.korda.signalr.internal.wire.json;

import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.asList;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.asMap;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.buildReferenceMessage;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.fromHex;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.loadWireFCases;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.parseVectorJson;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.toHex;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.utf8;

import io.github.izuloom.korda.signalr.HubValue;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireDecodeResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireDecoder;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireEncodeResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireEncoder;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireMessage;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireValue;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Standalone CLI cross-checker (non-JUnit) driving live bidirectional interoperability between Java's
 * {@link JsonBodyCodec} and the pinned .NET 11.0.1 {@code tests/signalr/dotnet/Codec} reference implementation,
 * including corrupted-body negative controls.
 */
public final class JsonDotnetCrossCheckMain {

    /**
     * Prevents instantiation of this CLI entry-point class.
     */
    private JsonDotnetCrossCheckMain() {}

    /**
     * Executes bidirectional Java-to-.NET and .NET-to-Java JSON Hub codec verification against the built .NET 11.0.1
     * {@code Codec.dll} plus corrupted-body negative proofs.
     *
     * @param args optional {@code --codec-dll <path>} pointing to {@code Codec.dll}
     * @throws IOException if spawning {@code dotnet} or reading vectors fails
     * @throws InterruptedException if waiting for a {@code dotnet} process is interrupted
     */
    public static void main(String[] args) throws IOException, InterruptedException {
        Path codecDll = resolveCodecDll(args);
        JsonBodyCodec codec = JsonBodyCodec.instance();
        Map<String, Object> root = loadWireFCases();

        int javaToDotnetCount = 0;
        int dotnetToJavaCount = 0;

        // Changing only the F08 result keeps the same message type and frame length.
        byte[] changed = utf8("{\"type\":3,\"invocationId\":\"i\",\"result\":\"b\"}\u001E");
        Map<String, Object> decodedChange = runDotnet(
                codecDll, "decode", "--protocol", "json", "--binder", "string", "--input-hex", toHex(changed));
        checkChangedResult(decodedChange, buildReferenceMessage("F08"), changed.length);

        // Check each F01..F16 exactly once against live .NET 11.0.1 JsonHubProtocol.
        var checked = new HashSet<String>();
        for (Object item : asList(root.get("cases"))) {
            Map<String, Object> c = asMap(item);
            if (!"json".equals(c.get("variant"))) {
                continue;
            }
            String caseId = (String) c.get("caseId");
            if (!checked.add(caseId)) {
                throw new AssertionError("Repeated JSON case " + caseId);
            }
            byte[] goldenFramed = fromHex((String) c.get("framedHex"));
            WireMessage msg = buildReferenceMessage(caseId);

            // Direction A: Java encodes -> .NET 11.0.1 JsonHubProtocol decodes!
            WireEncodeResult.Encoded javaEnc = (WireEncodeResult.Encoded) WireEncoder.encode(codec, msg);
            byte[] javaFramed = javaEnc.payload().toByteArray();
            if (!Arrays.equals(goldenFramed, javaFramed)) {
                throw new AssertionError("Java encoded bytes diverged from golden for " + caseId);
            }
            Map<String, Object> dotnetDec = runDotnet(
                    codecDll, "decode", "--protocol", "json", "--binder", "string", "--input-hex", toHex(javaFramed));
            if (!matchesMessage(dotnetDec, msg, javaFramed.length)) {
                throw new AssertionError(".NET mismatch for " + caseId + ": " + dotnetDec);
            }
            javaToDotnetCount++;

            // Direction B: .NET 11.0.1 JsonHubProtocol encodes -> Java WireDecoder + JsonBodyCodec decodes!
            String descriptorJson = buildDotnetDescriptorJson(caseId);
            Map<String, Object> dotnetEnc = runDotnet(
                    codecDll, "encode", "--protocol", "json", "--message-json", descriptorJson);
            byte[] dotnetFramed = fromHex((String) dotnetEnc.get("framedHex"));
            if (!Arrays.equals(goldenFramed, dotnetFramed)) {
                throw new AssertionError(".NET encoded bytes diverged from golden for " + caseId);
            }
            WireDecoder javaDec = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
            ByteBuffer input = ByteBuffer.wrap(dotnetFramed);
            WireDecodeResult res = javaDec.feed(input, true);
            if (!(res instanceof WireDecodeResult.Message m) || !msg.equals(m.message()) || input.hasRemaining()) {
                throw new AssertionError("Java failed to match .NET output for " + caseId + ": " + res);
            }
            dotnetToJavaCount++;
        }
        if (checked.size() != 16) {
            throw new AssertionError("Expected 16 distinct JSON cases, got " + checked);
        }

        // The CLI exposes argument counts. Check the actual strings and headers in the encoded JSON.
        Map<String, String> richHeaders = new LinkedHashMap<>();
        richHeaders.put("Foo", "Bar");
        richHeaders.put("KeyWith\nNew\r\nLines", "Still Works");
        String richArgument = "מחרוזת-\uD83D\uDE00";
        WireMessage.Invocation richInv = new WireMessage.Invocation(
                richHeaders,
                Optional.of("rich-01"),
                "Echo",
                List.of(WireValue.of(new HubValue.Text(richArgument))),
                List.of("up1"));
        WireEncodeResult.Encoded richEnc = (WireEncodeResult.Encoded) WireEncoder.encode(codec, richInv);
        byte[] richBytes = richEnc.payload().toByteArray();
        Map<String, Object> richDotnetDec = runDotnet(
                codecDll, "decode", "--protocol", "json", "--binder", "string", "--input-hex", toHex(richBytes));
        Map<String, Object> richBody = asMap(parseVectorJson(
                new String(richBytes, 0, richBytes.length - 1, StandardCharsets.UTF_8)));
        if (!matchesMessage(richDotnetDec, richInv, richBytes.length)
                || !richHeaders.equals(richBody.get("headers"))
                || !List.of(richArgument).equals(richBody.get("arguments"))
                || !richInv.streamIds().equals(richBody.get("streamIds"))) {
            throw new AssertionError(".NET failed to decode rich Java Invocation: " + richDotnetDec);
        }
        javaToDotnetCount++;

        WireMessage.Completion binaryComp = new WireMessage.Completion(
                Map.of(),
                "bin-01",
                new WireMessage.Completion.Outcome.Result(WireValue.of(new HubValue.Binary(new byte[] { 1, 2, 3 }))));
        WireEncodeResult.Encoded binEnc = (WireEncodeResult.Encoded) WireEncoder.encode(codec, binaryComp);
        Map<String, Object> binDotnetDec = runDotnet(
                codecDll, "decode", "--protocol", "json", "--binder", "string",
                "--input-hex", toHex(binEnc.payload().toByteArray()));
        if (!matchesMessage(binDotnetDec, binaryComp, binEnc.payload().length())) {
            throw new AssertionError(".NET failed to decode Base64 binary result as AQID: " + binDotnetDec);
        }
        javaToDotnetCount++;

        WireMessage.StreamItem decimalItem = new WireMessage.StreamItem(
                Map.of(),
                "dec-01",
                WireValue.of(new HubValue.Decimal(new BigDecimal("6.2831853071"))));
        WireEncodeResult.Encoded decEnc = (WireEncodeResult.Encoded) WireEncoder.encode(codec, decimalItem);
        Map<String, Object> decDotnetDec = runDotnet(
                codecDll, "decode", "--protocol", "json", "--binder", "object",
                "--input-hex", toHex(decEnc.payload().toByteArray()));
        if (!matchesMessage(decDotnetDec, decimalItem, decEnc.payload().length())) {
            throw new AssertionError(".NET failed to decode decimal StreamItem: " + decDotnetDec);
        }
        javaToDotnetCount++;

        // .NET encodes Sequence(Long.MAX_VALUE) -> Java decodes exact Long.MAX_VALUE.
        Map<String, Object> maxSeqDotnetEnc = runDotnet(
                codecDll, "encode", "--protocol", "json",
                "--message-json", "{\"type\":9,\"sequenceId\":9223372036854775807}");
        WireDecoder maxSeqDec = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
        WireDecodeResult maxSeqRes = maxSeqDec.feed(
                ByteBuffer.wrap(fromHex((String) maxSeqDotnetEnc.get("framedHex"))), true);
        if (!new WireDecodeResult.Message(new WireMessage.Sequence(Long.MAX_VALUE)).equals(maxSeqRes)) {
            throw new AssertionError("Java failed to decode .NET Sequence(Long.MAX_VALUE): " + maxSeqRes);
        }
        dotnetToJavaCount++;

        // 3. Corrupted-body negative proofs (prove independent .NET reader and Java reader both fail when corrupted).
        byte[] validF01 = ((WireEncodeResult.Encoded) WireEncoder.encode(codec, buildReferenceMessage("F01")))
                .payload().toByteArray();
        byte[] corruptedSyntax = validF01.clone();
        corruptedSyntax[0] = '[';
        Map<String, Object> dotnetCorruptSyntax = runDotnet(
                codecDll, "decode", "--protocol", "json", "--binder", "string",
                "--input-hex", toHex(corruptedSyntax));
        if (Boolean.TRUE.equals(dotnetCorruptSyntax.get("parsed")) || dotnetCorruptSyntax.get("error") == null) {
            throw new AssertionError("Expected .NET reader to reject corrupted syntax body: " + dotnetCorruptSyntax);
        }
        WireDecodeResult javaCorruptSyntax = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES)
                .feed(ByteBuffer.wrap(corruptedSyntax), true);
        if (!(javaCorruptSyntax instanceof WireDecodeResult.Failure)) {
            throw new AssertionError("Expected Java reader to reject corrupted syntax body: " + javaCorruptSyntax);
        }

        // Corrupt semantic completion by combining error + null result.
        byte[] corruptedCompletion = utf8("{\"type\":3,\"invocationId\":\"i\",\"error\":\"E\",\"result\":null}\u001E");
        Map<String, Object> dotnetCorruptComp = runDotnet(
                codecDll, "decode", "--protocol", "json", "--binder", "string",
                "--input-hex", toHex(corruptedCompletion));
        if (Boolean.TRUE.equals(dotnetCorruptComp.get("parsed")) || dotnetCorruptComp.get("error") == null) {
            throw new AssertionError("Expected .NET reader to reject error+result completion: " + dotnetCorruptComp);
        }
        WireDecodeResult javaCorruptComp = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES)
                .feed(ByteBuffer.wrap(corruptedCompletion), true);
        if (!(javaCorruptComp instanceof WireDecodeResult.Failure)) {
            throw new AssertionError("Expected Java reader to reject error+result completion: " + javaCorruptComp);
        }

        // Verify Int(BigInteger) precision check.
        WireMessage.StreamItem bigIntItem = new WireMessage.StreamItem(
                Map.of(), "bi-1", WireValue.of(new HubValue.Int(BigInteger.valueOf(Long.MIN_VALUE))));
        WireEncodeResult.Encoded biEnc = (WireEncodeResult.Encoded) WireEncoder.encode(codec, bigIntItem);
        Map<String, Object> biDotnetDec = runDotnet(
                codecDll, "decode", "--protocol", "json", "--binder", "object",
                "--input-hex", toHex(biEnc.payload().toByteArray()));
        if (!matchesMessage(biDotnetDec, bigIntItem, biEnc.payload().length())) {
            throw new AssertionError(".NET failed to decode Long.MIN_VALUE item: " + biDotnetDec);
        }
        javaToDotnetCount++;

        System.out.println("JSON_DOTNET_CROSS_CHECK=PASS"
                + " javaToDotnet=" + javaToDotnetCount
                + " dotnetToJava=" + dotnetToJavaCount
                + " corruptedControlsRejected=3");
    }

    /**
     * Requires the .NET reader to recognize the modified completion and distinguish it from F08.
     *
     * @param decoded response to the modified frame
     * @param original expected F08 completion with the original result
     * @param frameLength byte length shared by both frames
     * @throws AssertionError if the changed result is misread or matches the original
     */
    public static void checkChangedResult(Map<String, Object> decoded, WireMessage original, int frameLength) {
        var changed = new WireMessage.Completion(Map.of(), "i",
                new WireMessage.Completion.Outcome.Result(WireValue.of(new HubValue.Text("b"))));
        if (!matchesMessage(decoded, changed, frameLength) || matchesMessage(decoded, original, frameLength)) {
            throw new AssertionError("The .NET comparison failed to distinguish the changed F08 result: " + decoded);
        }
    }

    /**
     * Checks every field exposed by the .NET reader for either wire format, including nulls and result presence.
     * The reader reports counts for arguments and stream IDs. Exact frame comparisons cover their contents.
     *
     * @param decoded result of the Codec decode command
     * @param expected message supplied to the Java encoder
     * @param frameLength number of bytes in the complete framed input
     * @return whether the reader consumed the frame and returned the expected message
     * @throws IllegalArgumentException if a fixture contains an unsupported scalar
     */
    public static boolean matchesMessage(Map<String, Object> decoded, WireMessage expected, int frameLength) {
        String messageType = expected.getClass().getSimpleName() + "Message";
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("class", messageType);
        fields.put("type", BigInteger.valueOf(expected.type()));
        switch (expected) {
            case WireMessage.Invocation call -> {
                fields.put("invocationId", call.invocationId().orElse(null));
                fields.put("target", call.target());
                fields.put("argumentCount", BigInteger.valueOf(call.arguments().size()));
                fields.put("streamIdCount", BigInteger.valueOf(call.streamIds().size()));
            }
            case WireMessage.StreamInvocation call -> {
                fields.put("invocationId", call.invocationId());
                fields.put("target", call.target());
                fields.put("argumentCount", BigInteger.valueOf(call.arguments().size()));
                fields.put("streamIdCount", BigInteger.valueOf(call.streamIds().size()));
            }
            case WireMessage.StreamItem item -> {
                fields.put("invocationId", item.invocationId());
                fields.put("item", describedScalar(item.item()));
            }
            case WireMessage.Completion completion -> {
                fields.put("invocationId", completion.invocationId());
                var outcome = completion.outcome();
                fields.put("hasResult", outcome instanceof WireMessage.Completion.Outcome.Result);
                fields.put("result", outcome instanceof WireMessage.Completion.Outcome.Result result
                        ? describedScalar(result.value()) : null);
                fields.put("error", outcome instanceof WireMessage.Completion.Outcome.Error error
                        ? error.error() : null);
            }
            case WireMessage.CancelInvocation cancel -> fields.put("invocationId", cancel.invocationId());
            case WireMessage.Ping ping -> {}
            case WireMessage.Close close -> {
                fields.put("error", close.error().orElse(null));
                fields.put("allowReconnect", close.allowReconnect());
            }
            case WireMessage.Ack ack -> fields.put("sequenceId", BigInteger.valueOf(ack.sequenceId()));
            case WireMessage.Sequence sequence -> fields.put("sequenceId", BigInteger.valueOf(sequence.sequenceId()));
        }
        return Boolean.TRUE.equals(decoded.get("parsed")) && decoded.containsKey("error") && decoded.get("error") == null
                && BigInteger.valueOf(frameLength).equals(decoded.get("consumedBytes"))
                && BigInteger.ZERO.equals(decoded.get("remainingBytes"))
                && messageType.equals(decoded.get("messageType"))
                && fields.equals(decoded.get("message"));
    }

    /**
     * Renders the fixture scalar in the form exposed by Codec's item and completion descriptors.
     *
     * @param value bindable test value, with binary used only for JSON Base64
     * @return expected text, or null for a null payload
     * @throws IllegalArgumentException if the fixture has no supported scalar representation
     */
    private static String describedScalar(WireValue value) {
        return switch (value.toHubValue()) {
            case HubValue.Null ignored -> null;
            case HubValue.Text text -> text.value();
            case HubValue.Int integer -> integer.value().toString();
            case HubValue.Decimal decimal -> decimal.value().toString();
            case HubValue.Binary binary -> Base64.getEncoder().encodeToString(binary.value());
            default -> throw new IllegalArgumentException("Unsupported fixture scalar");
        };
    }

    /**
     * Resolves the path to the built .NET 11.0.1 {@code Codec.dll} from CLI args or repository conventions.
     *
     * @param args CLI arguments
     * @return absolute path to {@code Codec.dll}
     */
    private static Path resolveCodecDll(String[] args) {
        for (int i = 0; i + 1 < args.length; i++) {
            if ("--codec-dll".equals(args[i])) {
                return Path.of(args[i + 1]).toAbsolutePath();
            }
        }
        Path repoRoot = JsonTestSupport.vectorsDir().getParent().getParent().getParent();
        return repoRoot.resolve("tests/signalr/dotnet/Codec/bin/Debug/net11.0/Korda.SignalR.Codec.dll").toAbsolutePath();
    }

    /**
     * Invokes the .NET codec and drains its output streams concurrently. Both protocols share the same
     * JSON response format. The child is stopped on timeout or interruption before releasing the readers.
     *
     * @param codecDll path to {@code Codec.dll}
     * @param codecArgs subcommand and option arguments
     * @return parsed JSON output map
     * @throws IOException if executing {@code dotnet} fails
     * @throws InterruptedException if waiting for {@code dotnet} is interrupted
     * @throws AssertionError if the child exceeds 30 seconds or exits unsuccessfully
     */
    public static Map<String, Object> runDotnet(Path codecDll, String... codecArgs)
            throws IOException, InterruptedException {
        String[] cmd = new String[codecArgs.length + 2];
        cmd[0] = "dotnet";
        cmd[1] = codecDll.toString();
        System.arraycopy(codecArgs, 0, cmd, 2, codecArgs.length);
        try (var readers = Executors.newVirtualThreadPerTaskExecutor();
                Process proc = new ProcessBuilder(cmd).start()) {
            try {
                var output = readers.submit(proc.getInputStream()::readAllBytes);
                var diagnostics = readers.submit(proc.getErrorStream()::readAllBytes);
                if (!proc.waitFor(30, TimeUnit.SECONDS)) {
                    throw new AssertionError("dotnet Codec timed out");
                }
                String stdout = new String(output.get(), StandardCharsets.UTF_8).trim();
                String stderr = new String(diagnostics.get(), StandardCharsets.UTF_8).trim();
                if (proc.exitValue() != 0) {
                    throw new AssertionError("dotnet Codec exited " + proc.exitValue() + ": " + stderr + " " + stdout);
                }
                return asMap(parseVectorJson(stdout));
            } finally {
                if (proc.isAlive()) {
                    proc.destroyForcibly();
                }
            }
        } catch (ExecutionException failure) {
            throw new IOException("Failed to read dotnet Codec output", failure.getCause());
        }
    }

    /**
     * Builds the descriptor JSON accepted by {@code Codec encode --message-json} for reference case F01..F16.
     *
     * @param caseId reference case identifier ({@code "F01"}..{@code "F16"})
     * @return descriptor JSON string
     * @throws IllegalArgumentException if the case identifier is unknown
     */
    public static String buildDotnetDescriptorJson(String caseId) {
        return switch (caseId) {
            case "F01" -> "{\"type\":1,\"invocationId\":\"i\",\"target\":\"Echo\",\"arguments\":[\"a\"]}";
            case "F02" -> "{\"type\":1,\"target\":\"Echo\",\"arguments\":[\"a\"]}";
            case "F03" -> "{\"type\":1,\"headers\":{\"h\":\"v\"},\"invocationId\":\"i\",\"target\":\"Echo\",\"arguments\":[\"a\"],\"streamIds\":[\"u\"]}";
            case "F04" -> "{\"type\":2,\"invocationId\":\"i\",\"item\":\"a\"}";
            case "F05" -> "{\"type\":2,\"invocationId\":\"i\",\"item\":null}";
            case "F06" -> "{\"type\":3,\"invocationId\":\"i\",\"error\":\"E\"}";
            case "F07" -> "{\"type\":3,\"invocationId\":\"i\"}";
            case "F08" -> "{\"type\":3,\"invocationId\":\"i\",\"result\":\"a\"}";
            case "F09" -> "{\"type\":3,\"invocationId\":\"i\",\"result\":null}";
            case "F10" -> "{\"type\":4,\"invocationId\":\"i\",\"target\":\"Echo\",\"arguments\":[\"a\"]}";
            case "F11" -> "{\"type\":5,\"invocationId\":\"i\"}";
            case "F12" -> "{\"type\":6}";
            case "F13" -> "{\"type\":7}";
            case "F14" -> "{\"type\":7,\"error\":\"E\",\"allowReconnect\":true}";
            case "F15" -> "{\"type\":8,\"sequenceId\":1}";
            case "F16" -> "{\"type\":9,\"sequenceId\":1}";
            default -> throw new IllegalArgumentException("Unknown caseId: " + caseId);
        };
    }
}
