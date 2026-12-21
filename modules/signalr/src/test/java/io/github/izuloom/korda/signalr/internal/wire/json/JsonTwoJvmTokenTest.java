package io.github.izuloom.korda.signalr.internal.wire.json;

import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.asList;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.asMap;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.buildReferenceMessage;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.concat;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.fromHex;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.loadWireFCases;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.sha256Hex;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.toHex;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.utf8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.internal.wire.frame.BodyReadResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireEncodeResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireEncoder;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireErrorCode;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireMessage;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies SR-C02 two-JVM consistency by executing the SR-JSON F01..F16 and strict-rejection token checks in two
 * fresh JDK 27 child processes: one with default JVM flags and one with
 * {@code --sun-misc-unsafe-memory-access=deny -Dmsgpack.universal-buffer=true}.
 */
final class JsonTwoJvmTokenTest {

    private static final String MSGPACK_PROP = "msgpack.universal-buffer";

    /**
     * Launches two fresh JDK 27 subprocesses and asserts identical output digests, identical rejection categories,
     * zero exit codes, and no library mutation of global JVM properties.
     *
     * @param directory JUnit-managed directory for separate child output streams
     * @throws IOException if child JVM launch or output reading fails
     * @throws InterruptedException if waiting for a child JVM is interrupted
     */
    @Test
    void twoJvmDefaultAndDenyUnsafeMatchExactly(@TempDir Path directory) throws IOException, InterruptedException {
        SubprocessOutput defaultRun = runChildJvm(directory, List.of());
        SubprocessOutput denyUnsafeRun = runChildJvm(directory, List.of(
                "--sun-misc-unsafe-memory-access=deny",
                "-Dmsgpack.universal-buffer=true"));

        assertEquals(0, defaultRun.exitCode(), "Default JVM child failed: " + defaultRun.stderr());
        assertEquals(0, denyUnsafeRun.exitCode(), "Deny-unsafe JVM child failed: " + denyUnsafeRun.stderr());
        assertFalse(defaultRun.stdout().isBlank(), "Default JVM child produced empty output");
        assertEquals(defaultRun.stdout(), denyUnsafeRun.stdout(),
                "Default and --sun-misc-unsafe-memory-access=deny JVMs must produce identical bytes and rejections");
        assertTrue(defaultRun.stdout().contains("JSON_TWO_JVM_DIGEST="), defaultRun.stdout());
        assertTrue(defaultRun.stdout().contains("F_CASES=16"), defaultRun.stdout());
        assertTrue(denyUnsafeRun.stderr().isBlank(),
                "Expected clean stderr with --sun-misc-unsafe-memory-access=deny -Dmsgpack.universal-buffer=true, got: "
                        + denyUnsafeRun.stderr());
    }

    /**
     * Child JVM entry point executing all 16 JSON F01..F16 round-trips plus strict rejection probes and printing a
     * deterministic digest to stdout.
     *
     * @param args unused CLI arguments
     * @throws IOException if frozen vector files cannot be read
     */
    public static void main(String[] args) throws IOException {
        String propBefore = System.getProperty(MSGPACK_PROP);
        JsonBodyCodec codec = JsonBodyCodec.instance();
        Map<String, Object> root = loadWireFCases();

        StringBuilder report = new StringBuilder();
        int count = 0;
        for (Object item : asList(root.get("cases"))) {
            Map<String, Object> c = asMap(item);
            if (!"json".equals(c.get("variant"))) {
                continue;
            }
            count++;
            String caseId = (String) c.get("caseId");
            byte[] expectedUnframed = fromHex((String) c.get("unframedHex"));
            byte[] expectedFramed = fromHex((String) c.get("framedHex"));
            WireMessage expected = buildReferenceMessage(caseId);

            BodyReadResult readRes = codec.read(ByteBuffer.wrap(expectedUnframed));
            if (!(readRes instanceof BodyReadResult.Decoded decoded) || !expected.equals(decoded.message())) {
                throw new AssertionError("Read mismatch on " + caseId + ": " + readRes);
            }
            WireEncodeResult encRes = WireEncoder.encode(codec, expected);
            if (!(encRes instanceof WireEncodeResult.Encoded encoded)) {
                throw new AssertionError("Encode failed on " + caseId + ": " + encRes);
            }
            byte[] actualFramed = encoded.payload().toByteArray();
            if (!java.util.Arrays.equals(expectedFramed, actualFramed)) {
                throw new AssertionError("Framed byte mismatch on " + caseId);
            }
            report.append(caseId).append(':').append(toHex(actualFramed)).append('\n');
        }

        // Strict rejections: escaped duplicate key, UTF-8 BOM, unpaired escaped surrogate.
        WireErrorCode dupCode = requireFailureCode(codec, utf8("{\"type\":6,\"x\":1,\"\\u0078\":2}"),
                WireErrorCode.MALFORMED_FRAME);
        WireErrorCode bomCode = requireFailureCode(codec, concat(fromHex("efbbbf"), utf8("{\"type\":6}")),
                WireErrorCode.INVALID_UTF8);
        WireErrorCode surrCode = requireFailureCode(codec, utf8("{\"type\":6,\"k\":\"\\uD800\"}"),
                WireErrorCode.MALFORMED_FRAME);

        String propAfter = System.getProperty(MSGPACK_PROP);
        if (!java.util.Objects.equals(propBefore, propAfter)) {
            throw new AssertionError("Library mutated global property " + MSGPACK_PROP);
        }

        report.append("REJECTIONS=").append(dupCode).append(',').append(bomCode).append(',').append(surrCode).append('\n');
        String digest = sha256Hex(utf8(report.toString()));
        System.out.println("F_CASES=" + count);
        System.out.println("REJECTIONS=" + dupCode + "," + bomCode + "," + surrCode);
        System.out.println("JSON_TWO_JVM_DIGEST=" + digest);
    }

    /**
     * Asserts that decoding {@code input} fails with {@code expectedCode}.
     *
     * @param codec JSON body codec
     * @param input raw unframed bytes expected to fail
     * @param expectedCode expected wire error code
     * @return observed wire error code
     */
    private static WireErrorCode requireFailureCode(JsonBodyCodec codec, byte[] input, WireErrorCode expectedCode) {
        BodyReadResult res = codec.read(ByteBuffer.wrap(input));
        if (!(res instanceof BodyReadResult.Failure failure) || failure.code() != expectedCode) {
            throw new AssertionError("Expected failure " + expectedCode + ", got " + res);
        }
        return failure.code();
    }

    /**
     * Launches this test class's {@link #main(String[])} inside a fresh JDK 27 child process with {@code extraJvmArgs}.
     *
     * @param directory isolated capture directory reused after each process exits
     * @param extraJvmArgs JVM flags inserted before {@code -cp}
     * @return captured exit code, stdout, and stderr
     * @throws IOException if process creation fails
     * @throws InterruptedException if waiting for completion is interrupted
     */
    private static SubprocessOutput runChildJvm(Path directory, List<String> extraJvmArgs)
            throws IOException, InterruptedException {
        Path javaBin = Path.of(System.getProperty("java.home"), "bin", "java");
        String classpath = System.getProperty("java.class.path");
        List<String> cmd = new ArrayList<>();
        cmd.add(javaBin.toString());
        cmd.addAll(extraJvmArgs);
        cmd.add("-cp");
        cmd.add(classpath);
        cmd.add(JsonTwoJvmTokenTest.class.getName());

        Path stdout = directory.resolve("stdout");
        Path stderr = directory.resolve("stderr");
        Process proc = new ProcessBuilder(cmd)
                .redirectOutput(stdout.toFile())
                .redirectError(stderr.toFile())
                .start();
        try (proc) {
            try {
                if (!proc.waitFor(60, TimeUnit.SECONDS)) {
                    throw new AssertionError("Child JDK 27 probe timed out");
                }
                return new SubprocessOutput(proc.exitValue(), Files.readString(stdout), Files.readString(stderr));
            } finally {
                if (proc.isAlive()) {
                    proc.destroyForcibly().waitFor();
                }
            }
        }
    }

    /**
     * Captured result of a child JDK 27 process execution.
     *
     * @param exitCode process exit status
     * @param stdout captured standard output
     * @param stderr captured standard error
     */
    private record SubprocessOutput(int exitCode, String stdout, String stderr) {}
}
