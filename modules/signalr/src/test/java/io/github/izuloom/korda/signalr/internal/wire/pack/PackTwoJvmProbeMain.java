package io.github.izuloom.korda.signalr.internal.wire.pack;

import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.asList;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.asMap;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.buildDeeplyNestedCompletionUnframed;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.expectedReferenceMessage;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.fromHex;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.loadWireFCases;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.toHex;

import io.github.izuloom.korda.signalr.HubValue;
import io.github.izuloom.korda.signalr.internal.wire.frame.BodyReadResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.BodyWriteResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireEncodeResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireEncoder;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireMessage;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireValue;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Standalone child-JVM probe executed by {@link FramingPackIntegrationTest} under default JDK 27 options and under
 * {@code --sun-misc-unsafe-memory-access=deny -Dmsgpack.universal-buffer=true} to prove SR-C02 parity and zero
 * system-property mutation.
 */
public final class PackTwoJvmProbeMain {

    /**
     * Prevents instantiation of this CLI entry point.
     */
    private PackTwoJvmProbeMain() {}

    /**
     * Executes all 16 binary F01..F16 round-trips, complex value encodings, and rejection probes, printing a
     * deterministic summary to standard output.
     *
     * @param args unused CLI arguments
     * @throws Exception if reading frozen vector fixtures fails
     */
    public static void main(String[] args) throws Exception {
        String beforeProp = System.getProperty("msgpack.universal-buffer");
        MessagePackBodyCodec codec = MessagePackBodyCodec.instance();

        Map<String, Object> root = loadWireFCases();
        int count = 0;
        StringBuilder report = new StringBuilder();
        for (Object item : asList(root.get("cases"))) {
            Map<String, Object> c = asMap(item);
            if (!"messagepack".equals(c.get("variant"))) {
                continue;
            }
            String caseId = (String) c.get("caseId");
            byte[] unframed = fromHex((String) c.get("unframedHex"));
            byte[] framed = fromHex((String) c.get("framedHex"));
            WireMessage expected = expectedReferenceMessage(caseId);

            BodyReadResult read = codec.read(ByteBuffer.wrap(unframed).asReadOnlyBuffer());
            if (!(read instanceof BodyReadResult.Decoded dec) || !dec.message().equals(expected)) {
                throw new IllegalStateException("Read mismatch for " + caseId + ": " + read);
            }
            WireEncodeResult enc = WireEncoder.encode(codec, expected);
            if (!(enc instanceof WireEncodeResult.Encoded encoded)) {
                throw new IllegalStateException("Write failed for " + caseId + ": " + enc);
            }
            String actualFramedHex = toHex(encoded.payload().toByteArray());
            if (!actualFramedHex.equals(toHex(framed))) {
                throw new IllegalStateException("Golden mismatch for " + caseId + ": " + actualFramedHex);
            }
            report.append(caseId).append('=').append(actualFramedHex).append('\n');
            count++;
        }

        // Complex value round-trip (direct + heap buffers, binary, uint64, float64, nested map/seq).
        LinkedHashMap<String, HubValue> obj = new LinkedHashMap<>();
        obj.put("u64", new HubValue.Int(BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE)));
        obj.put("i64min", new HubValue.Int(BigInteger.valueOf(Long.MIN_VALUE)));
        obj.put("dec", new HubValue.Decimal(new BigDecimal("3.141592653589793")));
        obj.put("bin", new HubValue.Binary(new byte[] { 0x00, 0x1E, (byte) 0xFF }));
        obj.put("seq", new HubValue.Sequence(List.of(HubValue.Null.INSTANCE, new HubValue.Bool(true))));
        WireMessage.StreamItem complex = new WireMessage.StreamItem(
                Map.of("h", "v"), "id", WireValue.of(new HubValue.ObjectValue(obj)));
        BodyWriteResult.Encoded complexEnc = (BodyWriteResult.Encoded) codec.write(complex, 4096);
        ByteBuffer direct = ByteBuffer.allocateDirect(complexEnc.unframedBytes().length);
        direct.put(complexEnc.unframedBytes()).flip();
        BodyReadResult complexRead = codec.read(direct);
        if (!(complexRead instanceof BodyReadResult.Decoded cDec) || !cDec.message().equals(complex)) {
            throw new IllegalStateException("Complex round-trip mismatch: " + complexRead);
        }
        report.append("COMPLEX=").append(toHex(complexEnc.unframedBytes())).append('\n');

        // Rejection categories must match identically between default and universal-buffer JVMs.
        Map<String, byte[]> rejections = new LinkedHashMap<>();
        rejections.put("INVALID_UTF8_A1FF", fromHex("940280a169a1ff"));
        rejections.put("BIN_AS_STR_C40161", fromHex("960180a169c401619090"));
        rejections.put("RESERVED_C1", fromHex("9206c1"));
        rejections.put("EXTRA_ROOT_BYTE", fromHex("910600"));
        rejections.put("VOID_EXTRA_NIL", fromHex("950380a16902c0"));
        rejections.put("DUP_MAP_KEY", fromHex("940280a16982a16101a16102"));
        rejections.put("DEPTH_65", buildDeeplyNestedCompletionUnframed(64));
        rejections.put("DEPTH_100K", buildDeeplyNestedCompletionUnframed(100_000));
        for (Map.Entry<String, byte[]> entry : rejections.entrySet()) {
            BodyReadResult res = codec.read(ByteBuffer.wrap(entry.getValue()));
            if (!(res instanceof BodyReadResult.Failure fail)) {
                throw new IllegalStateException("Expected failure for " + entry.getKey() + ", got " + res);
            }
            report.append("REJECT_").append(entry.getKey()).append('=').append(fail.code()).append('\n');
        }

        String afterProp = System.getProperty("msgpack.universal-buffer");
        boolean mutated = !Objects.equals(beforeProp, afterProp);
        report.append("CASES=").append(count).append('\n');
        report.append("PROP_MUTATED=").append(mutated).append('\n');
        System.out.print(report);
    }
}
