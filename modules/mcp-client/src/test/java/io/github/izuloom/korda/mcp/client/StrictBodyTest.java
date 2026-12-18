package io.github.izuloom.korda.mcp.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.mcp.McpFailure;
import io.github.izuloom.korda.mcp.client.internal.StrictBody;
import io.modelcontextprotocol.client.transport.ResponseBodyHandlers;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.Flow;
import org.junit.jupiter.api.Test;

/**
 * Verifies ML10 strict UTF-8 split-buffer ingress protection against SDK replacement-character
 * collapse in {@link ResponseBodyHandlers}.
 */
class StrictBodyTest {
    private static final byte[] MALFORMED_HEX = HexFormat.of().parseHex("22c328220a");
    private static final byte[] LITERAL_FFFD_HEX = HexFormat.of().parseHex("22efbfbd28220a");
    private static final byte[] TRUNCATED_SCALAR = HexFormat.of().parseHex("22f09f99");
    private static final byte[] VALID_EMOJI = HexFormat.of().parseHex("22f09f9982220a");

    /** Confirms the ML10 SDK diagnostic control collapses malformed and literal U+FFFD inputs. */
    @Test
    void stockSdkDecodersCollapseMalformedAndLiteralReplacement() {
        String aggBad = ResponseBodyHandlers.decodeAggregateResponse(singleChunk(MALFORMED_HEX), 1024).block();
        String aggGood = ResponseBodyHandlers.decodeAggregateResponse(singleChunk(LITERAL_FFFD_HEX), 1024).block();
        assertEquals(aggGood, aggBad);

        List<String> linesBad = ResponseBodyHandlers.decodeLines(singleChunk(MALFORMED_HEX), 1024).collectList().block();
        List<String> linesGood = ResponseBodyHandlers.decodeLines(singleChunk(LITERAL_FFFD_HEX), 1024).collectList().block();
        assertEquals(linesGood, linesBad);
    }

    /** Verifies StrictBody rejects malformed bytes and accepts literal U+FFFD and 4-byte scalars at every split point. */
    @Test
    void guardedPublisherRejectsMalformedAndAcceptsValidAtEverySplitPoint() {
        for (int split = 0; split <= MALFORMED_HEX.length; split++) {
            Flow.Publisher<List<ByteBuffer>> badPub = StrictBody.guardPublisher(
                    splitPublisher(MALFORMED_HEX, split), 1024, false, "ml10");
            assertThrows(RuntimeException.class,
                    () -> ResponseBodyHandlers.decodeAggregateResponse(badPub, 1024).block());
        }

        for (int split = 0; split <= LITERAL_FFFD_HEX.length; split++) {
            Flow.Publisher<List<ByteBuffer>> goodPub = StrictBody.guardPublisher(
                    splitPublisher(LITERAL_FFFD_HEX, split), 1024, false, "ml10");
            String decoded = ResponseBodyHandlers.decodeAggregateResponse(goodPub, 1024).block();
            assertEquals("\"\uFFFD(\"\n", decoded);
        }

        for (int split = 0; split <= VALID_EMOJI.length; split++) {
            Flow.Publisher<List<ByteBuffer>> emojiPub = StrictBody.guardPublisher(
                    splitPublisher(VALID_EMOJI, split), 1024, false, "ml10");
            String decoded = ResponseBodyHandlers.decodeAggregateResponse(emojiPub, 1024).block();
            assertEquals("\"\uD83D\uDE42\"\n", decoded);
        }

        for (int split = 0; split <= TRUNCATED_SCALAR.length; split++) {
            Flow.Publisher<List<ByteBuffer>> truncPub = StrictBody.guardPublisher(
                    splitPublisher(TRUNCATED_SCALAR, split), 1024, false, "ml10");
            assertThrows(RuntimeException.class,
                    () -> ResponseBodyHandlers.decodeAggregateResponse(truncPub, 1024).block());
        }
    }

    /** Verifies byte-by-byte single-octet streaming preserves split multi-byte UTF-8 and rejects malformed tails. */
    @Test
    void singleByteStreamingHandlesAllBoundaries() {
        Flow.Publisher<List<ByteBuffer>> emojiOneByOne = StrictBody.guardPublisher(
                oneByteChunks(VALID_EMOJI), 1024, false, "ml10");
        assertEquals("\"\uD83D\uDE42\"\n", ResponseBodyHandlers.decodeAggregateResponse(emojiOneByOne, 1024).block());

        Flow.Publisher<List<ByteBuffer>> badOneByOne = StrictBody.guardPublisher(
                oneByteChunks(MALFORMED_HEX), 1024, false, "ml10");
        assertThrows(RuntimeException.class,
                () -> ResponseBodyHandlers.decodeAggregateResponse(badOneByOne, 1024).block());
    }

    /** Verifies StrictLineInputStream rejects malformed UTF-8 and oversized unterminated frames before SDK decode. */
    @Test
    void strictLineInputStreamEnforcesUtf8AndFrameCap() throws IOException {
        try (StrictBody.StrictLineInputStream good =
                new StrictBody.StrictLineInputStream(new ByteArrayInputStream(VALID_EMOJI), 1024)) {
            byte[] read = good.readAllBytes();
            assertEquals("\"\uD83D\uDE42\"\n", new String(read, StandardCharsets.UTF_8));
        }

        try (StrictBody.StrictLineInputStream bad =
                new StrictBody.StrictLineInputStream(new ByteArrayInputStream(MALFORMED_HEX), 1024)) {
            assertThrows(IOException.class, bad::readAllBytes);
        }

        byte[] oversized = "a".repeat(2048).getBytes(StandardCharsets.UTF_8);
        try (StrictBody.StrictLineInputStream over =
                new StrictBody.StrictLineInputStream(new ByteArrayInputStream(oversized), 1024)) {
            assertThrows(IOException.class, over::readAllBytes);
        }

        McpFailure failure = assertThrows(McpFailure.class,
                () -> StrictBody.decodeStrictUtf8(MALFORMED_HEX, 1024, "trace1"));
        assertEquals("PROTOCOL", failure.code());
        assertNotEquals("", failure.traceId());
        assertTrue(StrictBody.decodeStrictUtf8(LITERAL_FFFD_HEX, 1024, "trace1").contains("\uFFFD"));
    }

    /** Creates a Flow publisher emitting all bytes in one buffer. */
    private static Flow.Publisher<List<ByteBuffer>> singleChunk(byte[] bytes) {
        return splitPublisher(bytes, bytes.length);
    }

    /** Creates a Flow publisher splitting {@code bytes} at index {@code split}. */
    private static Flow.Publisher<List<ByteBuffer>> splitPublisher(byte[] bytes, int split) {
        return subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
            private boolean sent;

            /** Emits the two split slices and completes. */
            @Override
            public void request(long n) {
                if (sent || n <= 0) {
                    return;
                }
                sent = true;
                if (split > 0) {
                    byte[] a = new byte[split];
                    System.arraycopy(bytes, 0, a, 0, split);
                    subscriber.onNext(List.of(ByteBuffer.wrap(a)));
                }
                if (split < bytes.length) {
                    byte[] b = new byte[bytes.length - split];
                    System.arraycopy(bytes, split, b, 0, b.length);
                    subscriber.onNext(List.of(ByteBuffer.wrap(b)));
                }
                subscriber.onComplete();
            }

            /** Marks cancelled. */
            @Override
            public void cancel() {
                sent = true;
            }
        });
    }

    /** Creates a Flow publisher emitting each byte as its own 1-byte ByteBuffer. */
    private static Flow.Publisher<List<ByteBuffer>> oneByteChunks(byte[] bytes) {
        return subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
            private boolean done;

            /** Emits all 1-byte buffers sequentially and completes. */
            @Override
            public void request(long n) {
                if (done || n <= 0) {
                    return;
                }
                done = true;
                List<ByteBuffer> buffers = new ArrayList<>(bytes.length);
                for (byte b : bytes) {
                    buffers.add(ByteBuffer.wrap(new byte[] {b}));
                }
                subscriber.onNext(buffers);
                subscriber.onComplete();
            }

            /** Marks cancelled. */
            @Override
            public void cancel() {
                done = true;
            }
        });
    }
}
