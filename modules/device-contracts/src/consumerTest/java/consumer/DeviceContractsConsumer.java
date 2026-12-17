package consumer;

import io.github.izuloom.korda.device.Ack;
import io.github.izuloom.korda.device.CallOptions;
import io.github.izuloom.korda.device.CancelAck;
import io.github.izuloom.korda.device.CancelState;
import io.github.izuloom.korda.device.Capability;
import io.github.izuloom.korda.device.CatalogChange;
import io.github.izuloom.korda.device.CatalogPage;
import io.github.izuloom.korda.device.Codec;
import io.github.izuloom.korda.device.Decision;
import io.github.izuloom.korda.device.DeviceException;
import io.github.izuloom.korda.device.Dispatch;
import io.github.izuloom.korda.device.DispatchResult;
import io.github.izuloom.korda.device.Endpoint;
import io.github.izuloom.korda.device.Evidence;
import io.github.izuloom.korda.device.InvocationContext;
import io.github.izuloom.korda.device.Lease;
import io.github.izuloom.korda.device.Manifest;
import io.github.izuloom.korda.device.Method;
import io.github.izuloom.korda.device.Principal;
import io.github.izuloom.korda.device.Problem;
import io.github.izuloom.korda.device.Progress;
import io.github.izuloom.korda.device.Receipt;
import io.github.izuloom.korda.device.Reservation;
import io.github.izuloom.korda.device.Selection;
import io.github.izuloom.korda.device.Services;
import io.github.izuloom.korda.device.TransferOffer;
import io.github.izuloom.korda.device.Verdict;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * Standalone external Java 17 / JDK 27 / GraalVM Native Image consumer verifying the published
 * {@code device-contracts} API without any internal package imports or reflection.
 */
public final class DeviceContractsConsumer {
    /** Prevents instantiation of this consumer entry point. */
    private DeviceContractsConsumer() {}

    /**
     * Exercises all public value types, {@link Services} registration/freeze/invoke, {@link Evidence}
     * erasure, {@link Dispatch} canonical digest verification and negative error paths.
     *
     * @param args unused CLI arguments
     * @throws Exception if any contract assertion fails
     */
    public static void main(String[] args) throws Exception {
        Endpoint ep = new Endpoint("pc-2", "worker", "i-4");
        Codec<String> inCodec = new SimpleEchoCodec("demo.input", "text");
        Codec<String> outCodec = new SimpleEchoCodec("demo.output", "echo");
        Method<String, String> echo = new Method<>(
                "demo", "echo", 1, "demo.read", 4, false, false, inCodec, outCodec);
        Capability cap = echo.capability();

        Services services = new Services();
        services.register(echo, (ctx, in) -> CompletableFuture.completedFuture(in));
        Manifest manifest = services.manifest(ep, 1L);
        if (manifest.methods().size() != 1 || !manifest.methods().get(0).equals(cap)) {
            throw new AssertionError("Manifest mismatch");
        }
        try {
            services.register(echo, (ctx, in) -> CompletableFuture.completedFuture(in));
            throw new AssertionError("Register after freeze must fail");
        } catch (IllegalStateException expected) {
            // Expected after freeze
        }

        Principal principal = new Principal("tenant1", "s1", 1_800_000_060_000L, 0L);
        CallOptions opts = new CallOptions("r9", "k9", 1_800_000_010_000L, "t9", "g9");
        InvocationContext ctx = new InvocationContext(
                ep, principal, opts, 7L, () -> false, progress -> false);
        byte[] input = "{\"text\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
        byte[] output = services.invoke(cap, ctx, input).toCompletableFuture().join();
        if (!"{\"echo\":\"ok\"}".equals(new String(output, StandardCharsets.UTF_8))) {
            throw new AssertionError("Unexpected echo output: " + new String(output, StandardCharsets.UTF_8));
        }

        // Verify unsupported capability rejection before handler
        Capability wrongScope = new Capability(
                "demo", "echo", 1, "demo.admin", 4, false, false, "demo.input", "demo.output");
        try {
            services.invoke(wrongScope, ctx, input).toCompletableFuture().join();
            throw new AssertionError("Wrong scope must fail");
        } catch (CompletionException ce) {
            if (!(ce.getCause() instanceof DeviceException de) || !"UNSUPPORTED".equals(de.problem().code())) {
                throw new AssertionError("Expected UNSUPPORTED");
            }
        }

        // Verify canonical dispatch digest and reservation key
        String expectedDigest = "cc5ea06e1bb774726b870973dcc6b0d14dc8f572d39f426d790be842f5293179";
        Dispatch dispatch = new Dispatch(principal, ep, cap, opts, expectedDigest, input, 0);
        DispatchResult dr = new DispatchResult(Optional.of(output), Optional.empty());
        String keyHex = sha256Framed("tenant1", "s1", "k9");
        Reservation res = new Reservation(keyHex, dispatch.digest(), 7L, Reservation.State.COMPLETE, Optional.of(dr));

        // Verify remaining public value carriers and sanitized toString
        byte[] cred = "synthetic-cred".getBytes(StandardCharsets.UTF_8);
        Evidence evidence = new Evidence("c7", cred);
        byte[] copy = evidence.credential();
        if (!Arrays.equals(cred, copy)) {
            throw new AssertionError("Evidence credential copy mismatch");
        }
        Arrays.fill(copy, (byte) 0);
        evidence.close();
        try {
            evidence.credential();
            throw new AssertionError("Closed Evidence must reject credential read");
        } catch (IllegalStateException expected) {
            // Expected after close
        }

        Lease lease = new Lease(ep, "n1", "c7", 7L, 1_800_000_030_000L);
        Decision decision = new Decision(Verdict.ALLOW, "p1", 1_800_000_030_000L, "d1");
        CatalogPage page = new CatalogPage(List.of(manifest), Optional.empty(), Optional.of("wt-1"));
        CatalogChange change = new CatalogChange(1L, ep, false, Optional.of(manifest));
        Selection sel = new Selection(Selection.Mode.FIXED, Optional.of(ep));
        Progress prog = new Progress("r9", 1L, "{\"p\":1}".getBytes(StandardCharsets.UTF_8));
        CancelAck cack = new CancelAck("r9", CancelState.REGISTERED);
        String rcDig = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(output));
        Receipt receipt = new Receipt("a", 1L, "rc1", 1L, rcDig, output);
        Ack ack = new Ack("a", 1L);
        TransferOffer offer = new TransferOffer(
                "tr01", "f1", TransferOffer.Direction.UPLOAD, 3L,
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                1_800_000_010_000L, "gt");
        Problem prob = new Problem("BUSY", "Overloaded", true, 1000L, "t9");
        if (!"Problem".equals(prob.toString()) || !"Evidence".equals(evidence.toString())) {
            throw new AssertionError("Sanitized toString violated");
        }

        System.out.println("DEVICE_CONTRACTS_CONSUMER_OK:"
                + res.state() + ":" + lease.epoch() + ":" + decision.verdict() + ":"
                + page.entries().size() + ":" + change.revision() + ":" + sel.mode() + ":"
                + prog.seq() + ":" + cack.state() + ":" + receipt.seq() + ":" + ack.through() + ":"
                + offer.directionOfBytes());
    }

    /**
     * Computes length-prefixed UTF-8 SHA-256 over the supplied strings.
     *
     * @param parts ordered strings
     * @return lowercase 64-hex SHA-256 string
     * @throws Exception if SHA-256 is unavailable
     */
    private static String sha256Framed(String... parts) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (String p : parts) {
            byte[] b = p.getBytes(StandardCharsets.UTF_8);
            out.write((b.length >>> 24) & 0xFF);
            out.write((b.length >>> 16) & 0xFF);
            out.write((b.length >>> 8) & 0xFF);
            out.write(b.length & 0xFF);
            out.write(b);
        }
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(out.toByteArray()));
    }

    /**
     * Minimal deterministic echo codec used by the standalone external consumer.
     */
    private static final class SimpleEchoCodec implements Codec<String> {
        private final String schemaId;
        private final String key;

        /**
         * Creates a simple single-field codec.
         *
         * @param schemaId opaque schema ID
         * @param key JSON property name
         */
        SimpleEchoCodec(String schemaId, String key) {
            this.schemaId = schemaId;
            this.key = key;
        }

        /**
         * Returns the schema identifier.
         *
         * @return schema identifier
         */
        @Override
        public String schemaId() {
            return schemaId;
        }

        /**
         * Encodes a plain ASCII value into compact UTF-8 JSON.
         *
         * @param value string to encode
         * @return UTF-8 JSON bytes
         */
        @Override
        public byte[] encode(String value) {
            return ("{\"" + key + "\":\"" + value + "\"}").getBytes(StandardCharsets.UTF_8);
        }

        /**
         * Decodes a compact single-field JSON object.
         *
         * @param payload UTF-8 JSON bytes
         * @return decoded string value
         */
        @Override
        public String decode(byte[] payload) {
            String s = new String(payload, StandardCharsets.UTF_8).trim();
            String prefix = "{\"" + key + "\":\"";
            if (!s.startsWith(prefix) || !s.endsWith("\"}")) {
                throw new IllegalArgumentException("Malformed payload");
            }
            return s.substring(prefix.length(), s.length() - 2);
        }
    }
}
