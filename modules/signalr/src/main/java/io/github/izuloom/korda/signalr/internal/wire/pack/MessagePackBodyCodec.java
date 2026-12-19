package io.github.izuloom.korda.signalr.internal.wire.pack;

import io.github.izuloom.korda.signalr.HubValue;
import io.github.izuloom.korda.signalr.internal.wire.frame.BodyCodec;
import io.github.izuloom.korda.signalr.internal.wire.frame.BodyReadResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.BodyWriteResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.HubProtocol;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireErrorCode;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireMessage;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireValue;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.msgpack.core.ExtensionTypeHeader;
import org.msgpack.core.MessageFormat;
import org.msgpack.core.MessagePack;
import org.msgpack.core.MessagePackException;
import org.msgpack.core.MessagePacker;
import org.msgpack.core.MessageStringCodingException;
import org.msgpack.core.MessageUnpacker;
import org.msgpack.core.buffer.OutputStreamBufferOutput;
import org.msgpack.value.ValueType;

/**
 * Stateless, thread-safe MessagePack SignalR Hub body codec implementing {@link BodyCodec} over {@code msgpack-core}
 * with bounded structural traversal, strict UTF-8 and duplicate-key validation, and zero global JVM state mutation.
 */
public final class MessagePackBodyCodec implements BodyCodec {

    /** Shared stateless singleton instance of the MessagePack Hub body codec. */
    public static final MessagePackBodyCodec INSTANCE = new MessagePackBodyCodec();

    /** Maximum permitted nested container depth including the root Hub message array at depth 1. */
    private static final int MAX_DEPTH = 64;

    /** Maximum string byte size accepted by the underlying unpacker configuration (1 MiB). */
    private static final int MAX_STRING_SIZE_LIMIT = 1_048_576;

    /** Bounded initial capacity used for lists, maps, and key sets so peer counts never drive huge preallocations. */
    private static final int INITIAL_COLLECTION_CAPACITY = 16;

    /** Fixed scratch buffer size used when skipping binary or extension payload bytes. */
    private static final int SKIP_SCRATCH_BYTES = 4096;

    /** Completion result kind discriminant for an error string (arity 5). */
    private static final int COMPLETION_ERROR = 1;

    /** Completion result kind discriminant for a void result (arity 4). */
    private static final int COMPLETION_VOID = 2;

    /** Completion result kind discriminant for a payload result including explicit null (arity 5). */
    private static final int COMPLETION_RESULT = 3;

    /** Shared empty byte array for zero-length binary payloads. */
    private static final byte[] EMPTY_BYTES = new byte[0];

    /** Minimum signed 64-bit integer representable in MessagePack ({@code -2^63}). */
    private static final BigInteger MIN_INT64 = BigInteger.valueOf(Long.MIN_VALUE);

    /** Maximum unsigned 64-bit integer representable in MessagePack ({@code 2^64 - 1}). */
    private static final BigInteger MAX_UINT64 = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);

    /**
     * Unpacker configuration disabling str/bin coercion and enforcing strict UTF-8 reporting.
     * Never reads or mutates {@code msgpack.universal-buffer}.
     */
    private static final MessagePack.UnpackerConfig UNPACKER_CONFIG = MessagePack.DEFAULT_UNPACKER_CONFIG
            .withAllowReadingStringAsBinary(false)
            .withAllowReadingBinaryAsString(false)
            .withActionOnMalformedString(CodingErrorAction.REPORT)
            .withActionOnUnmappableString(CodingErrorAction.REPORT)
            .withStringSizeLimit(MAX_STRING_SIZE_LIMIT);

    /**
     * Creates a stateless MessagePack Hub body codec instance.
     */
    public MessagePackBodyCodec() {}

    /**
     * Returns the shared stateless singleton instance of {@link MessagePackBodyCodec}.
     *
     * @return shared codec instance
     */
    public static MessagePackBodyCodec instance() {
        return INSTANCE;
    }

    /**
     * Returns {@link HubProtocol#MESSAGEPACK}.
     *
     * @return MessagePack Hub protocol identifier
     */
    @Override
    public HubProtocol protocol() {
        return HubProtocol.MESSAGEPACK;
    }

    /**
     * Decodes a single complete, unframed MessagePack Hub message body without mutating or retaining the caller buffer.
     *
     * @param unframedBody read-only or caller-owned buffer containing one unframed MessagePack body
     * @return decoded Hub message, skipped unrecognized message type, or typed wire failure
     * @throws NullPointerException if {@code unframedBody} is null
     */
    @Override
    public BodyReadResult read(ByteBuffer unframedBody) {
        Objects.requireNonNull(unframedBody, "unframedBody");
        ByteBuffer view = unframedBody.duplicate();
        int totalBytes = view.remaining();
        if (totalBytes == 0) {
            return new BodyReadResult.Failure(WireErrorCode.MALFORMED_FRAME, "MessagePack Hub frame body is empty");
        }
        byte[] data = new byte[totalBytes];
        view.get(data);

        try (MessageUnpacker unpacker = UNPACKER_CONFIG.newUnpacker(data)) {
            int itemCount = unpackArrayHeaderChecked(unpacker, totalBytes);
            if (itemCount < 1) {
                return new BodyReadResult.Failure(
                        WireErrorCode.MALFORMED_FRAME, "MessagePack Hub message array must contain a message type");
            }
            int messageType = unpackInt32Checked(unpacker, "messageType");
            BodyReadResult result = switch (messageType) {
                case 1 -> readInvocation(unpacker, totalBytes, itemCount);
                case 2 -> readStreamItem(unpacker, totalBytes, itemCount);
                case 3 -> readCompletion(unpacker, totalBytes, itemCount);
                case 4 -> readStreamInvocation(unpacker, totalBytes, itemCount);
                case 5 -> readCancelInvocation(unpacker, totalBytes, itemCount);
                case 6 -> readPing(unpacker, totalBytes, itemCount);
                case 7 -> readClose(unpacker, totalBytes, itemCount);
                case 8 -> readAck(unpacker, totalBytes, itemCount);
                case 9 -> readSequence(unpacker, totalBytes, itemCount);
                default -> readUnknownMessageType(unpacker, totalBytes, itemCount, messageType);
            };
            requireExactEndOfBody(unpacker, totalBytes);
            return result;
        } catch (WireFailureException e) {
            return new BodyReadResult.Failure(e.code, e.safeDetail);
        } catch (MessageStringCodingException _) {
            return new BodyReadResult.Failure(
                    WireErrorCode.INVALID_UTF8, "MessagePack string contained invalid UTF-8 bytes");
        } catch (MessagePackException | IOException _) {
            return new BodyReadResult.Failure(
                    WireErrorCode.MALFORMED_FRAME, "Malformed or truncated MessagePack Hub frame body");
        }
    }

    /**
     * Serializes an immutable Hub message into bounded unframed MessagePack bytes without publishing partial output.
     *
     * @param message immutable Hub message to serialize
     * @param maxBodyBytes maximum permitted unframed body length in bytes
     * @return encoded unframed bytes or a typed local failure publishing zero bytes
     * @throws NullPointerException if {@code message} is null
     * @throws IllegalArgumentException if {@code maxBodyBytes} is less than 1
     */
    @Override
    public BodyWriteResult write(WireMessage message, int maxBodyBytes) {
        Objects.requireNonNull(message, "message");
        if (maxBodyBytes < 1) {
            throw new IllegalArgumentException("maxBodyBytes must be at least 1");
        }

        BodyWriteResult.Failure validationFailure = validateOutgoing(message);
        if (validationFailure != null) {
            return validationFailure;
        }

        BoundedByteArrayOutputStream out = new BoundedByteArrayOutputStream(maxBodyBytes);
        int bufferSize = Math.min(maxBodyBytes, 8192);
        try (MessagePacker packer = MessagePack.DEFAULT_PACKER_CONFIG.newPacker(
                new OutputStreamBufferOutput(out, bufferSize))) {
            writeMessage(packer, message);
            packer.flush();
            if (out.size() > maxBodyBytes) {
                return new BodyWriteResult.Failure(
                        WireErrorCode.FRAME_TOO_LARGE, "Encoded MessagePack body exceeds maximum body byte limit");
            }
            return new BodyWriteResult.Encoded(out.toByteArray());
        } catch (BodyLimitExceededException _) {
            return new BodyWriteResult.Failure(
                    WireErrorCode.FRAME_TOO_LARGE, "Encoded MessagePack body exceeds maximum body byte limit");
        } catch (IOException | RuntimeException _) {
            return new BodyWriteResult.Failure(
                    WireErrorCode.SERIALIZATION_FAILED, "Failed to serialize MessagePack Hub message");
        }
    }

    /**
     * Decodes a type 1 {@link WireMessage.Invocation} envelope supporting legacy 5-slot and standard 6+-slot layouts.
     *
     * @param unpacker active MessagePack unpacker positioned at slot 1
     * @param totalBytes total body byte length
     * @param itemCount declared root array length
     * @return decoded invocation result
     * @throws IOException if unpacking fails
     */
    private static BodyReadResult readInvocation(MessageUnpacker unpacker, int totalBytes, int itemCount)
            throws IOException {
        if (itemCount < 5) {
            throw new WireFailureException(
                    WireErrorCode.MALFORMED_FRAME, "Invocation array requires at least 5 elements");
        }
        Map<String, String> headers = readHeaders(unpacker, totalBytes);
        Optional<String> invocationId = readOptionalInvocationId(unpacker, totalBytes);
        String target = readNonEmptyString(unpacker, totalBytes, "target");
        List<WireValue> arguments = readArgumentsArray(unpacker, totalBytes);
        List<String> streamIds = itemCount >= 6 ? readStreamIdsArray(unpacker, totalBytes) : List.of();
        skipTrailingSlots(unpacker, totalBytes, itemCount - (itemCount >= 6 ? 6 : 5));
        return new BodyReadResult.Decoded(
                new WireMessage.Invocation(headers, invocationId, target, arguments, streamIds));
    }

    /**
     * Decodes a type 2 {@link WireMessage.StreamItem} envelope ({@code [2, H, I, V, ...]}).
     *
     * @param unpacker active MessagePack unpacker positioned at slot 1
     * @param totalBytes total body byte length
     * @param itemCount declared root array length
     * @return decoded stream item result
     * @throws IOException if unpacking fails
     */
    private static BodyReadResult readStreamItem(MessageUnpacker unpacker, int totalBytes, int itemCount)
            throws IOException {
        if (itemCount < 4) {
            throw new WireFailureException(
                    WireErrorCode.MALFORMED_FRAME, "StreamItem array requires at least 4 elements");
        }
        Map<String, String> headers = readHeaders(unpacker, totalBytes);
        String invocationId = readNonEmptyString(unpacker, totalBytes, "invocationId");
        WireValue item = readPayloadValue(unpacker, totalBytes, 1);
        skipTrailingSlots(unpacker, totalBytes, itemCount - 4);
        return new BodyReadResult.Decoded(new WireMessage.StreamItem(headers, invocationId, item));
    }

    /**
     * Decodes a type 3 {@link WireMessage.Completion} envelope enforcing exact arity (5 for error/result, 4 for void).
     *
     * @param unpacker active MessagePack unpacker positioned at slot 1
     * @param totalBytes total body byte length
     * @param itemCount declared root array length
     * @return decoded completion result
     * @throws IOException if unpacking fails
     */
    private static BodyReadResult readCompletion(MessageUnpacker unpacker, int totalBytes, int itemCount)
            throws IOException {
        if (itemCount != 4 && itemCount != 5) {
            throw new WireFailureException(
                    WireErrorCode.MALFORMED_FRAME, "Completion array length must be exactly 4 or 5");
        }
        Map<String, String> headers = readHeaders(unpacker, totalBytes);
        String invocationId = readNonEmptyString(unpacker, totalBytes, "invocationId");
        int resultKind = unpackInt32Checked(unpacker, "resultKind");
        WireMessage.Completion.Outcome outcome = switch (resultKind) {
            case COMPLETION_ERROR -> {
                if (itemCount != 5) {
                    throw new WireFailureException(
                            WireErrorCode.MALFORMED_FRAME, "Error completion requires exactly 5 array elements");
                }
                String error = unpackStringChecked(unpacker, totalBytes);
                yield new WireMessage.Completion.Outcome.Error(error);
            }
            case COMPLETION_VOID -> {
                if (itemCount != 4) {
                    throw new WireFailureException(
                            WireErrorCode.MALFORMED_FRAME, "Void completion requires exactly 4 array elements");
                }
                yield WireMessage.Completion.Outcome.VoidResult.INSTANCE;
            }
            case COMPLETION_RESULT -> {
                if (itemCount != 5) {
                    throw new WireFailureException(
                            WireErrorCode.MALFORMED_FRAME, "Value completion requires exactly 5 array elements");
                }
                WireValue value = readPayloadValue(unpacker, totalBytes, 1);
                yield new WireMessage.Completion.Outcome.Result(value);
            }
            default -> throw new WireFailureException(
                    WireErrorCode.MALFORMED_FRAME, "Invalid completion resultKind");
        };
        return new BodyReadResult.Decoded(new WireMessage.Completion(headers, invocationId, outcome));
    }

    /**
     * Decodes a type 4 {@link WireMessage.StreamInvocation} envelope supporting legacy 5-slot and standard 6+-slot
     * layouts.
     *
     * @param unpacker active MessagePack unpacker positioned at slot 1
     * @param totalBytes total body byte length
     * @param itemCount declared root array length
     * @return decoded stream invocation result
     * @throws IOException if unpacking fails
     */
    private static BodyReadResult readStreamInvocation(MessageUnpacker unpacker, int totalBytes, int itemCount)
            throws IOException {
        if (itemCount < 5) {
            throw new WireFailureException(
                    WireErrorCode.MALFORMED_FRAME, "StreamInvocation array requires at least 5 elements");
        }
        Map<String, String> headers = readHeaders(unpacker, totalBytes);
        String invocationId = readNonEmptyString(unpacker, totalBytes, "invocationId");
        String target = readNonEmptyString(unpacker, totalBytes, "target");
        List<WireValue> arguments = readArgumentsArray(unpacker, totalBytes);
        List<String> streamIds = itemCount >= 6 ? readStreamIdsArray(unpacker, totalBytes) : List.of();
        skipTrailingSlots(unpacker, totalBytes, itemCount - (itemCount >= 6 ? 6 : 5));
        return new BodyReadResult.Decoded(
                new WireMessage.StreamInvocation(headers, invocationId, target, arguments, streamIds));
    }

    /**
     * Decodes a type 5 {@link WireMessage.CancelInvocation} envelope ({@code [5, H, I, ...]}).
     *
     * @param unpacker active MessagePack unpacker positioned at slot 1
     * @param totalBytes total body byte length
     * @param itemCount declared root array length
     * @return decoded cancel invocation result
     * @throws IOException if unpacking fails
     */
    private static BodyReadResult readCancelInvocation(MessageUnpacker unpacker, int totalBytes, int itemCount)
            throws IOException {
        if (itemCount < 3) {
            throw new WireFailureException(
                    WireErrorCode.MALFORMED_FRAME, "CancelInvocation array requires at least 3 elements");
        }
        Map<String, String> headers = readHeaders(unpacker, totalBytes);
        String invocationId = readNonEmptyString(unpacker, totalBytes, "invocationId");
        skipTrailingSlots(unpacker, totalBytes, itemCount - 3);
        return new BodyReadResult.Decoded(new WireMessage.CancelInvocation(headers, invocationId));
    }

    /**
     * Decodes a type 6 {@link WireMessage.Ping} envelope ({@code [6, ...]}), skipping bounded trailing elements.
     *
     * @param unpacker active MessagePack unpacker positioned at slot 1
     * @param totalBytes total body byte length
     * @param itemCount declared root array length
     * @return decoded ping result
     * @throws IOException if unpacking fails
     */
    private static BodyReadResult readPing(MessageUnpacker unpacker, int totalBytes, int itemCount)
            throws IOException {
        skipTrailingSlots(unpacker, totalBytes, itemCount - 1);
        return new BodyReadResult.Decoded(WireMessage.Ping.INSTANCE);
    }

    /**
     * Decodes a type 7 {@link WireMessage.Close} envelope supporting legacy 2-slot and standard 3+-slot layouts.
     *
     * @param unpacker active MessagePack unpacker positioned at slot 1
     * @param totalBytes total body byte length
     * @param itemCount declared root array length
     * @return decoded close result
     * @throws IOException if unpacking fails
     */
    private static BodyReadResult readClose(MessageUnpacker unpacker, int totalBytes, int itemCount)
            throws IOException {
        if (itemCount < 2) {
            throw new WireFailureException(
                    WireErrorCode.MALFORMED_FRAME, "Close array requires at least 2 elements");
        }
        Optional<String> error = readNullableString(unpacker, totalBytes);
        boolean allowReconnect = itemCount >= 3 && unpackBooleanChecked(unpacker);
        skipTrailingSlots(unpacker, totalBytes, itemCount - (itemCount >= 3 ? 3 : 2));
        return new BodyReadResult.Decoded(new WireMessage.Close(error, allowReconnect));
    }

    /**
     * Decodes a type 8 {@link WireMessage.Ack} envelope ({@code [8, Q, ...]}).
     *
     * @param unpacker active MessagePack unpacker positioned at slot 1
     * @param totalBytes total body byte length
     * @param itemCount declared root array length
     * @return decoded ack result
     * @throws IOException if unpacking fails
     */
    private static BodyReadResult readAck(MessageUnpacker unpacker, int totalBytes, int itemCount)
            throws IOException {
        if (itemCount < 2) {
            throw new WireFailureException(
                    WireErrorCode.MALFORMED_FRAME, "Ack array requires at least 2 elements");
        }
        long sequenceId = unpackInt64Checked(unpacker);
        skipTrailingSlots(unpacker, totalBytes, itemCount - 2);
        return new BodyReadResult.Decoded(new WireMessage.Ack(sequenceId));
    }

    /**
     * Decodes a type 9 {@link WireMessage.Sequence} envelope ({@code [9, Q, ...]}).
     *
     * @param unpacker active MessagePack unpacker positioned at slot 1
     * @param totalBytes total body byte length
     * @param itemCount declared root array length
     * @return decoded sequence result
     * @throws IOException if unpacking fails
     */
    private static BodyReadResult readSequence(MessageUnpacker unpacker, int totalBytes, int itemCount)
            throws IOException {
        if (itemCount < 2) {
            throw new WireFailureException(
                    WireErrorCode.MALFORMED_FRAME, "Sequence array requires at least 2 elements");
        }
        long sequenceId = unpackInt64Checked(unpacker);
        skipTrailingSlots(unpacker, totalBytes, itemCount - 2);
        return new BodyReadResult.Decoded(new WireMessage.Sequence(sequenceId));
    }

    /**
     * Validates all remaining elements of an unrecognized future integer message type within structural and depth
     * bounds and returns {@link BodyReadResult.Skipped}.
     *
     * @param unpacker active MessagePack unpacker positioned at slot 1
     * @param totalBytes total body byte length
     * @param itemCount declared root array length
     * @param messageType unrecognized integer message type
     * @return skipped message result
     * @throws IOException if unpacking fails
     */
    private static BodyReadResult readUnknownMessageType(
            MessageUnpacker unpacker, int totalBytes, int itemCount, int messageType) throws IOException {
        skipTrailingSlots(unpacker, totalBytes, itemCount - 1);
        return new BodyReadResult.Skipped(messageType);
    }

    /**
     * Reads a MessagePack Hub headers map (slot 1 on types 1..5), requiring non-empty unique string keys and non-empty
     * string values.
     *
     * @param unpacker active MessagePack unpacker
     * @param totalBytes total body byte length
     * @return ordered headers map
     * @throws IOException if unpacking fails
     */
    private static Map<String, String> readHeaders(MessageUnpacker unpacker, int totalBytes) throws IOException {
        int count = unpackMapHeaderChecked(unpacker, totalBytes);
        if (count == 0) {
            return Map.of();
        }
        Map<String, String> headers = new LinkedHashMap<>(Math.min(count, INITIAL_COLLECTION_CAPACITY));
        for (int i = 0; i < count; i++) {
            String key = readNonEmptyString(unpacker, totalBytes, "header key");
            String value = readNonEmptyString(unpacker, totalBytes, "header value");
            if (headers.putIfAbsent(key, value) != null) {
                throw new WireFailureException(WireErrorCode.MALFORMED_FRAME, "Duplicate header key");
            }
        }
        return headers;
    }

    /**
     * Reads an optional invocation ID (slot 2 of type 1), accepting {@code nil} or string and normalizing empty string
     * to {@link Optional#empty()}.
     *
     * @param unpacker active MessagePack unpacker
     * @param totalBytes total body byte length
     * @return optional non-empty invocation identifier
     * @throws IOException if unpacking fails
     */
    private static Optional<String> readOptionalInvocationId(MessageUnpacker unpacker, int totalBytes)
            throws IOException {
        MessageFormat fmt = peekFormatChecked(unpacker);
        if (fmt == MessageFormat.NIL) {
            unpacker.unpackNil();
            return Optional.empty();
        }
        String id = unpackStringChecked(unpacker, totalBytes);
        return id.isEmpty() ? Optional.empty() : Optional.of(id);
    }

    /**
     * Reads a nullable string field (such as Close error), preserving empty strings as present.
     *
     * @param unpacker active MessagePack unpacker
     * @param totalBytes total body byte length
     * @return empty if {@code nil}, or present string
     * @throws IOException if unpacking fails
     */
    private static Optional<String> readNullableString(MessageUnpacker unpacker, int totalBytes) throws IOException {
        MessageFormat fmt = peekFormatChecked(unpacker);
        if (fmt == MessageFormat.NIL) {
            unpacker.unpackNil();
            return Optional.empty();
        }
        return Optional.of(unpackStringChecked(unpacker, totalBytes));
    }

    /**
     * Reads a mandatory non-empty UTF-8 string field.
     *
     * @param unpacker active MessagePack unpacker
     * @param totalBytes total body byte length
     * @param fieldName safe static field name for diagnostics
     * @return non-empty validated string
     * @throws IOException if unpacking fails
     */
    private static String readNonEmptyString(MessageUnpacker unpacker, int totalBytes, String fieldName)
            throws IOException {
        String value = unpackStringChecked(unpacker, totalBytes);
        if (value.isEmpty()) {
            throw new WireFailureException(WireErrorCode.MALFORMED_FRAME, "Empty " + fieldName + " is not permitted");
        }
        return value;
    }

    /**
     * Reads the positional {@code arguments} array at depth 2 of a type 1 or type 4 invocation.
     *
     * @param unpacker active MessagePack unpacker
     * @param totalBytes total body byte length
     * @return ordered list of validated payload wire values
     * @throws IOException if unpacking fails
     */
    private static List<WireValue> readArgumentsArray(MessageUnpacker unpacker, int totalBytes) throws IOException {
        int count = unpackArrayHeaderChecked(unpacker, totalBytes);
        if (count == 0) {
            return List.of();
        }
        List<WireValue> args = new ArrayList<>(Math.min(count, INITIAL_COLLECTION_CAPACITY));
        for (int i = 0; i < count; i++) {
            args.add(readPayloadValue(unpacker, totalBytes, 2));
        }
        return args;
    }

    /**
     * Reads the optional {@code streamIds} array (slot 5 of type 1 or type 4), requiring non-empty string entries.
     *
     * @param unpacker active MessagePack unpacker
     * @param totalBytes total body byte length
     * @return ordered list of non-empty stream identifiers
     * @throws IOException if unpacking fails
     */
    private static List<String> readStreamIdsArray(MessageUnpacker unpacker, int totalBytes) throws IOException {
        int count = unpackArrayHeaderChecked(unpacker, totalBytes);
        if (count == 0) {
            return List.of();
        }
        List<String> streamIds = new ArrayList<>(Math.min(count, INITIAL_COLLECTION_CAPACITY));
        for (int i = 0; i < count; i++) {
            streamIds.add(readNonEmptyString(unpacker, totalBytes, "streamId"));
        }
        return streamIds;
    }

    /**
     * Skips {@code count} trailing root-array slots using bounded validation at parent depth 1.
     *
     * @param unpacker active MessagePack unpacker
     * @param totalBytes total body byte length
     * @param count number of trailing elements to validate and ignore
     * @throws IOException if unpacking fails
     */
    private static void skipTrailingSlots(MessageUnpacker unpacker, int totalBytes, int count) throws IOException {
        for (int i = 0; i < count; i++) {
            skipBoundedValue(unpacker, totalBytes, 1);
        }
    }

    /**
     * Reads a single payload value (argument, stream item, or completion result) with strict structural validation.
     * Extensions and non-finite floats produce {@link WireValue.Unbindable} after validating all sibling nodes.
     *
     * @param unpacker active MessagePack unpacker
     * @param totalBytes total body byte length
     * @param parentDepth container depth of the enclosing array or map
     * @return bindable {@link HubValue} or {@link WireValue.Unbindable} marker
     * @throws IOException if unpacking fails
     */
    private static WireValue readPayloadValue(MessageUnpacker unpacker, int totalBytes, int parentDepth)
            throws IOException {
        MessageFormat fmt = peekFormatChecked(unpacker);
        return switch (fmt) {
            case NEVER_USED -> throw new WireFailureException(
                    WireErrorCode.MALFORMED_FRAME, "Reserved MessagePack format byte 0xC1 is forbidden");
            case NIL -> {
                unpacker.unpackNil();
                yield WireValue.of(HubValue.Null.INSTANCE);
            }
            case BOOLEAN -> WireValue.of(new HubValue.Bool(unpacker.unpackBoolean()));
            case POSFIXINT, NEGFIXINT, UINT8, UINT16, UINT32, UINT64, INT8, INT16, INT32, INT64 ->
                    WireValue.of(new HubValue.Int(unpacker.unpackBigInteger()));
            case FLOAT32 -> {
                double widened = unpacker.unpackFloat();
                if (!Double.isFinite(widened)) {
                    yield WireValue.unbindable("non-finite float");
                }
                yield WireValue.of(new HubValue.Decimal(BigDecimal.valueOf(widened)));
            }
            case FLOAT64 -> {
                double d = unpacker.unpackDouble();
                if (!Double.isFinite(d)) {
                    yield WireValue.unbindable("non-finite float");
                }
                yield WireValue.of(new HubValue.Decimal(BigDecimal.valueOf(d)));
            }
            case FIXSTR, STR8, STR16, STR32 -> WireValue.of(new HubValue.Text(unpackStringChecked(unpacker, totalBytes)));
            case BIN8, BIN16, BIN32 -> WireValue.of(new HubValue.Binary(unpackBinaryChecked(unpacker, totalBytes)));
            case FIXEXT1, FIXEXT2, FIXEXT4, FIXEXT8, FIXEXT16, EXT8, EXT16, EXT32 -> {
                consumeExtensionChecked(unpacker, totalBytes);
                yield WireValue.unbindable("unsupported extension");
            }
            case FIXARRAY, ARRAY16, ARRAY32 -> readPayloadArray(unpacker, totalBytes, parentDepth);
            case FIXMAP, MAP16, MAP32 -> readPayloadMap(unpacker, totalBytes, parentDepth);
        };
    }

    /**
     * Reads a payload array while enforcing the 64-container depth cap and remaining-byte anti-DoS check.
     *
     * @param unpacker active MessagePack unpacker
     * @param totalBytes total body byte length
     * @param parentDepth enclosing container depth
     * @return {@link HubValue.Sequence} wrapped as {@link WireValue}, or {@link WireValue.Unbindable} if any child is
     *     unbindable
     * @throws IOException if unpacking fails
     */
    private static WireValue readPayloadArray(MessageUnpacker unpacker, int totalBytes, int parentDepth)
            throws IOException {
        int depth = parentDepth + 1;
        if (depth > MAX_DEPTH) {
            throw new WireFailureException(
                    WireErrorCode.DEPTH_EXCEEDED, "MessagePack container nesting exceeded maximum depth of 64");
        }
        int count = unpackArrayHeaderChecked(unpacker, totalBytes);
        if (count == 0) {
            return WireValue.of(new HubValue.Sequence(List.of()));
        }
        List<HubValue> elements = new ArrayList<>(Math.min(count, INITIAL_COLLECTION_CAPACITY));
        String unbindableReason = null;
        for (int i = 0; i < count; i++) {
            if (unbindableReason == null) {
                WireValue child = readPayloadValue(unpacker, totalBytes, depth);
                if (child instanceof WireValue.Bound bound) {
                    elements.add(bound.value());
                } else {
                    unbindableReason = ((WireValue.Unbindable) child).reason();
                    elements = null;
                }
            } else {
                skipBoundedValue(unpacker, totalBytes, depth);
            }
        }
        if (unbindableReason != null) {
            return WireValue.unbindable(unbindableReason);
        }
        return WireValue.of(new HubValue.Sequence(elements));
    }

    /**
     * Reads a payload map enforcing unique UTF-8 string keys, the 64-container depth cap, and remaining-byte bounds.
     *
     * @param unpacker active MessagePack unpacker
     * @param totalBytes total body byte length
     * @param parentDepth enclosing container depth
     * @return {@link HubValue.ObjectValue} wrapped as {@link WireValue}, or {@link WireValue.Unbindable} if any entry
     *     value is unbindable
     * @throws IOException if unpacking fails
     */
    private static WireValue readPayloadMap(MessageUnpacker unpacker, int totalBytes, int parentDepth)
            throws IOException {
        int depth = parentDepth + 1;
        if (depth > MAX_DEPTH) {
            throw new WireFailureException(
                    WireErrorCode.DEPTH_EXCEEDED, "MessagePack container nesting exceeded maximum depth of 64");
        }
        int count = unpackMapHeaderChecked(unpacker, totalBytes);
        if (count == 0) {
            return WireValue.of(new HubValue.ObjectValue(Map.of()));
        }
        Map<String, HubValue> fields = new LinkedHashMap<>(Math.min(count, INITIAL_COLLECTION_CAPACITY));
        Set<String> seenKeys = null;
        String unbindableReason = null;
        for (int i = 0; i < count; i++) {
            String key = unpackStringChecked(unpacker, totalBytes);
            if (unbindableReason == null) {
                if (fields.containsKey(key)) {
                    throw new WireFailureException(WireErrorCode.MALFORMED_FRAME, "Duplicate map key");
                }
                WireValue child = readPayloadValue(unpacker, totalBytes, depth);
                if (child instanceof WireValue.Bound bound) {
                    fields.put(key, bound.value());
                } else {
                    unbindableReason = ((WireValue.Unbindable) child).reason();
                    seenKeys = new HashSet<>(fields.keySet());
                    seenKeys.add(key);
                    fields = null;
                }
            } else {
                if (!seenKeys.add(key)) {
                    throw new WireFailureException(WireErrorCode.MALFORMED_FRAME, "Duplicate map key");
                }
                skipBoundedValue(unpacker, totalBytes, depth);
            }
        }
        if (unbindableReason != null) {
            return WireValue.unbindable(unbindableReason);
        }
        return WireValue.of(new HubValue.ObjectValue(fields));
    }

    /**
     * Structurally validates and skips an ignored MessagePack value within the 64-container depth cap, enforcing no
     * {@code 0xC1}, valid UTF-8 strings, unique string map keys, and exact remaining-byte bounds.
     *
     * @param unpacker active MessagePack unpacker
     * @param totalBytes total body byte length
     * @param parentDepth enclosing container depth
     * @throws IOException if unpacking fails
     */
    private static void skipBoundedValue(MessageUnpacker unpacker, int totalBytes, int parentDepth)
            throws IOException {
        MessageFormat fmt = peekFormatChecked(unpacker);
        switch (fmt) {
            case NEVER_USED -> throw new WireFailureException(
                    WireErrorCode.MALFORMED_FRAME, "Reserved MessagePack format byte 0xC1 is forbidden");
            case NIL -> unpacker.unpackNil();
            case BOOLEAN -> unpacker.unpackBoolean();
            case POSFIXINT, NEGFIXINT, UINT8, UINT16, UINT32, UINT64, INT8, INT16, INT32, INT64 ->
                    unpacker.unpackBigInteger();
            case FLOAT32 -> unpacker.unpackFloat();
            case FLOAT64 -> unpacker.unpackDouble();
            case FIXSTR, STR8, STR16, STR32 -> unpackStringChecked(unpacker, totalBytes);
            case BIN8, BIN16, BIN32 -> skipBinaryChecked(unpacker, totalBytes);
            case FIXEXT1, FIXEXT2, FIXEXT4, FIXEXT8, FIXEXT16, EXT8, EXT16, EXT32 ->
                    consumeExtensionChecked(unpacker, totalBytes);
            case FIXARRAY, ARRAY16, ARRAY32 -> {
                int depth = parentDepth + 1;
                if (depth > MAX_DEPTH) {
                    throw new WireFailureException(
                            WireErrorCode.DEPTH_EXCEEDED, "Ignored MessagePack nesting exceeded maximum depth of 64");
                }
                int count = unpackArrayHeaderChecked(unpacker, totalBytes);
                for (int i = 0; i < count; i++) {
                    skipBoundedValue(unpacker, totalBytes, depth);
                }
            }
            case FIXMAP, MAP16, MAP32 -> {
                int depth = parentDepth + 1;
                if (depth > MAX_DEPTH) {
                    throw new WireFailureException(
                            WireErrorCode.DEPTH_EXCEEDED, "Ignored MessagePack nesting exceeded maximum depth of 64");
                }
                int count = unpackMapHeaderChecked(unpacker, totalBytes);
                Set<String> seenKeys = new HashSet<>(Math.min(count, INITIAL_COLLECTION_CAPACITY));
                for (int i = 0; i < count; i++) {
                    String key = unpackStringChecked(unpacker, totalBytes);
                    if (!seenKeys.add(key)) {
                        throw new WireFailureException(WireErrorCode.MALFORMED_FRAME, "Duplicate ignored map key");
                    }
                    skipBoundedValue(unpacker, totalBytes, depth);
                }
            }
        }
    }

    /**
     * Peeks the next {@link MessageFormat} token, rejecting premature EOF and reserved {@code 0xC1}.
     *
     * @param unpacker active MessagePack unpacker
     * @return validated next format marker
     * @throws IOException if peeking fails
     */
    private static MessageFormat peekFormatChecked(MessageUnpacker unpacker) throws IOException {
        if (!unpacker.hasNext()) {
            throw new WireFailureException(WireErrorCode.MALFORMED_FRAME, "Unexpected end of MessagePack body");
        }
        MessageFormat fmt = unpacker.getNextFormat();
        if (fmt == MessageFormat.NEVER_USED) {
            throw new WireFailureException(
                    WireErrorCode.MALFORMED_FRAME, "Reserved MessagePack format byte 0xC1 is forbidden");
        }
        return fmt;
    }

    /**
     * Unpacks a MessagePack array header after verifying array format and checking {@code count <= remainingBytes}.
     *
     * @param unpacker active MessagePack unpacker
     * @param totalBytes total body byte length
     * @return validated non-negative array length
     * @throws IOException if unpacking fails
     */
    private static int unpackArrayHeaderChecked(MessageUnpacker unpacker, int totalBytes) throws IOException {
        MessageFormat fmt = peekFormatChecked(unpacker);
        if (fmt.getValueType() != ValueType.ARRAY) {
            throw new WireFailureException(WireErrorCode.MALFORMED_FRAME, "Expected MessagePack array");
        }
        int count = unpacker.unpackArrayHeader();
        if (count < 0 || (long) count > remainingBytes(unpacker, totalBytes)) {
            throw new WireFailureException(
                    WireErrorCode.MALFORMED_FRAME, "Declared MessagePack array count exceeds remaining frame bytes");
        }
        return count;
    }

    /**
     * Unpacks a MessagePack map header after verifying map format and checking {@code count * 2L <= remainingBytes}.
     *
     * @param unpacker active MessagePack unpacker
     * @param totalBytes total body byte length
     * @return validated non-negative map entry count
     * @throws IOException if unpacking fails
     */
    private static int unpackMapHeaderChecked(MessageUnpacker unpacker, int totalBytes) throws IOException {
        MessageFormat fmt = peekFormatChecked(unpacker);
        if (fmt.getValueType() != ValueType.MAP) {
            throw new WireFailureException(WireErrorCode.MALFORMED_FRAME, "Expected MessagePack map");
        }
        int count = unpacker.unpackMapHeader();
        if (count < 0 || (long) count * 2L > remainingBytes(unpacker, totalBytes)) {
            throw new WireFailureException(
                    WireErrorCode.MALFORMED_FRAME, "Declared MessagePack map count exceeds remaining frame bytes");
        }
        return count;
    }

    /**
     * Unpacks a MessagePack {@code str} token strictly without binary coercion, checking byte bounds and strict UTF-8
     * Unicode scalar decoding before returning.
     *
     * @param unpacker active MessagePack unpacker
     * @param totalBytes total body byte length
     * @return decoded Unicode scalar string
     * @throws IOException if unpacking fails
     */
    private static String unpackStringChecked(MessageUnpacker unpacker, int totalBytes) throws IOException {
        MessageFormat fmt = peekFormatChecked(unpacker);
        if (fmt.getValueType() != ValueType.STRING) {
            throw new WireFailureException(WireErrorCode.MALFORMED_FRAME, "Expected MessagePack string");
        }
        int len = unpacker.unpackRawStringHeader();
        if (len < 0 || (long) len > remainingBytes(unpacker, totalBytes)) {
            throw new WireFailureException(
                    WireErrorCode.MALFORMED_FRAME, "Declared MessagePack string length exceeds remaining frame bytes");
        }
        if (len == 0) {
            return "";
        }
        byte[] raw = unpacker.readPayload(len);
        CharsetDecoder decoder = StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        String decoded;
        try {
            decoded = decoder.decode(ByteBuffer.wrap(raw)).toString();
        } catch (CharacterCodingException _) {
            throw new WireFailureException(
                    WireErrorCode.INVALID_UTF8, "MessagePack string contained invalid UTF-8 bytes");
        }
        if (!hasOnlyUnicodeScalars(decoded)) {
            throw new WireFailureException(
                    WireErrorCode.INVALID_UTF8, "MessagePack string contained an unpaired surrogate");
        }
        return decoded;
    }

    /**
     * Unpacks a MessagePack {@code bin} token strictly without string coercion, checking byte bounds before reading.
     *
     * @param unpacker active MessagePack unpacker
     * @param totalBytes total body byte length
     * @return owned binary payload bytes
     * @throws IOException if unpacking fails
     */
    private static byte[] unpackBinaryChecked(MessageUnpacker unpacker, int totalBytes) throws IOException {
        MessageFormat fmt = peekFormatChecked(unpacker);
        if (fmt.getValueType() != ValueType.BINARY) {
            throw new WireFailureException(WireErrorCode.MALFORMED_FRAME, "Expected MessagePack binary payload");
        }
        int len = unpacker.unpackBinaryHeader();
        if (len < 0 || (long) len > remainingBytes(unpacker, totalBytes)) {
            throw new WireFailureException(
                    WireErrorCode.MALFORMED_FRAME, "Declared MessagePack binary length exceeds remaining frame bytes");
        }
        if (len == 0) {
            return EMPTY_BYTES;
        }
        return unpacker.readPayload(len);
    }

    /**
     * Validates and skips a MessagePack {@code bin} payload using bounded constant scratch memory.
     *
     * @param unpacker active MessagePack unpacker
     * @param totalBytes total body byte length
     * @throws IOException if unpacking fails
     */
    private static void skipBinaryChecked(MessageUnpacker unpacker, int totalBytes) throws IOException {
        MessageFormat fmt = peekFormatChecked(unpacker);
        if (fmt.getValueType() != ValueType.BINARY) {
            throw new WireFailureException(WireErrorCode.MALFORMED_FRAME, "Expected MessagePack binary payload");
        }
        int len = unpacker.unpackBinaryHeader();
        if (len < 0 || (long) len > remainingBytes(unpacker, totalBytes)) {
            throw new WireFailureException(
                    WireErrorCode.MALFORMED_FRAME, "Declared MessagePack binary length exceeds remaining frame bytes");
        }
        skipExactBytes(unpacker, len);
    }

    /**
     * Validates an extension header (including type byte and payload byte length against remaining bytes) and consumes
     * its payload using bounded constant scratch memory.
     *
     * @param unpacker active MessagePack unpacker
     * @param totalBytes total body byte length
     * @throws IOException if unpacking fails
     */
    private static void consumeExtensionChecked(MessageUnpacker unpacker, int totalBytes) throws IOException {
        MessageFormat fmt = peekFormatChecked(unpacker);
        if (fmt.getValueType() != ValueType.EXTENSION) {
            throw new WireFailureException(WireErrorCode.MALFORMED_FRAME, "Expected MessagePack extension");
        }
        ExtensionTypeHeader header = unpacker.unpackExtensionTypeHeader();
        int len = header.getLength();
        if (len < 0 || (long) len > remainingBytes(unpacker, totalBytes)) {
            throw new WireFailureException(
                    WireErrorCode.MALFORMED_FRAME, "Declared MessagePack extension length exceeds remaining bytes");
        }
        skipExactBytes(unpacker, len);
    }

    /**
     * Consumes exactly {@code length} raw payload bytes from {@code unpacker} in fixed-size chunks.
     *
     * @param unpacker active MessagePack unpacker
     * @param length non-negative number of bytes to consume
     * @throws IOException if reading fails
     */
    private static void skipExactBytes(MessageUnpacker unpacker, int length) throws IOException {
        if (length == 0) {
            return;
        }
        byte[] scratch = new byte[Math.min(length, SKIP_SCRATCH_BYTES)];
        int remaining = length;
        while (remaining > 0) {
            int chunk = Math.min(remaining, scratch.length);
            unpacker.readPayload(scratch, 0, chunk);
            remaining -= chunk;
        }
    }

    /**
     * Unpacks a signed 32-bit integer token, rejecting non-integers and values outside {@code int} range.
     *
     * @param unpacker active MessagePack unpacker
     * @param fieldName safe static field name for diagnostics
     * @return decoded signed 32-bit integer
     * @throws IOException if unpacking fails
     */
    private static int unpackInt32Checked(MessageUnpacker unpacker, String fieldName) throws IOException {
        MessageFormat fmt = peekFormatChecked(unpacker);
        if (fmt.getValueType() != ValueType.INTEGER) {
            throw new WireFailureException(
                    WireErrorCode.MALFORMED_FRAME, "Expected 32-bit integer for " + fieldName);
        }
        return unpacker.unpackInt();
    }

    /**
     * Unpacks a signed 64-bit integer token, rejecting non-integers and unsigned values exceeding
     * {@link Long#MAX_VALUE}.
     *
     * @param unpacker active MessagePack unpacker
     * @return decoded signed 64-bit integer
     * @throws IOException if unpacking fails
     */
    private static long unpackInt64Checked(MessageUnpacker unpacker) throws IOException {
        MessageFormat fmt = peekFormatChecked(unpacker);
        if (fmt.getValueType() != ValueType.INTEGER) {
            throw new WireFailureException(WireErrorCode.MALFORMED_FRAME, "Expected signed 64-bit integer sequenceId");
        }
        return unpacker.unpackLong();
    }

    /**
     * Unpacks a strict MessagePack boolean token.
     *
     * @param unpacker active MessagePack unpacker
     * @return decoded boolean
     * @throws IOException if unpacking fails
     */
    private static boolean unpackBooleanChecked(MessageUnpacker unpacker) throws IOException {
        MessageFormat fmt = peekFormatChecked(unpacker);
        if (fmt != MessageFormat.BOOLEAN) {
            throw new WireFailureException(WireErrorCode.MALFORMED_FRAME, "Expected MessagePack boolean");
        }
        return unpacker.unpackBoolean();
    }

    /**
     * Verifies that zero unread trailing bytes remain in the unframed MessagePack body.
     *
     * @param unpacker active MessagePack unpacker
     * @param totalBytes total body byte length
     * @throws IOException if checking remaining input fails
     */
    private static void requireExactEndOfBody(MessageUnpacker unpacker, int totalBytes) throws IOException {
        if (unpacker.hasNext() || unpacker.getTotalReadBytes() != totalBytes) {
            throw new WireFailureException(
                    WireErrorCode.MALFORMED_FRAME, "Trailing root bytes after MessagePack Hub message array");
        }
    }

    /**
     * Returns the exact number of unread bytes remaining in the bounded body.
     *
     * @param unpacker active MessagePack unpacker
     * @param totalBytes total body byte length
     * @return non-negative remaining unread byte count
     */
    private static long remainingBytes(MessageUnpacker unpacker, int totalBytes) {
        return (long) totalBytes - unpacker.getTotalReadBytes();
    }

    /**
     * Validates an entire outgoing {@link WireMessage} before any bytes are packed, enforcing MessagePack header
     * non-emptiness, bindable payloads, depth limit 64, and integer/decimal range rules.
     *
     * @param message outgoing wire message
     * @return {@code null} if valid, or a typed {@link BodyWriteResult.Failure}
     */
    private static BodyWriteResult.Failure validateOutgoing(WireMessage message) {
        return switch (message) {
            case WireMessage.Invocation inv -> {
                BodyWriteResult.Failure h = validateOutgoingHeaders(inv.headers());
                if (h != null) {
                    yield h;
                }
                for (WireValue arg : inv.arguments()) {
                    BodyWriteResult.Failure f = validateOutgoingWireValue(arg, 2);
                    if (f != null) {
                        yield f;
                    }
                }
                yield null;
            }
            case WireMessage.StreamInvocation sinv -> {
                BodyWriteResult.Failure h = validateOutgoingHeaders(sinv.headers());
                if (h != null) {
                    yield h;
                }
                for (WireValue arg : sinv.arguments()) {
                    BodyWriteResult.Failure f = validateOutgoingWireValue(arg, 2);
                    if (f != null) {
                        yield f;
                    }
                }
                yield null;
            }
            case WireMessage.StreamItem si -> {
                BodyWriteResult.Failure h = validateOutgoingHeaders(si.headers());
                yield h != null ? h : validateOutgoingWireValue(si.item(), 1);
            }
            case WireMessage.Completion comp -> {
                BodyWriteResult.Failure h = validateOutgoingHeaders(comp.headers());
                if (h != null) {
                    yield h;
                }
                if (comp.outcome() instanceof WireMessage.Completion.Outcome.Result r) {
                    yield validateOutgoingWireValue(r.value(), 1);
                }
                yield null;
            }
            case WireMessage.CancelInvocation cancel -> validateOutgoingHeaders(cancel.headers());
            case WireMessage.Ping _, WireMessage.Close _, WireMessage.Ack _, WireMessage.Sequence _ -> null;
        };
    }

    /**
     * Validates that all MessagePack header keys and values are non-empty strings.
     *
     * @param headers outgoing headers map
     * @return {@code null} if valid, or {@link WireErrorCode#SERIALIZATION_FAILED}
     */
    private static BodyWriteResult.Failure validateOutgoingHeaders(Map<String, String> headers) {
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey().isEmpty() || entry.getValue().isEmpty()) {
                return new BodyWriteResult.Failure(
                        WireErrorCode.SERIALIZATION_FAILED,
                        "MessagePack headers require non-empty keys and values");
            }
        }
        return null;
    }

    /**
     * Validates an outgoing {@link WireValue}, rejecting {@link WireValue.Unbindable} and recursively checking its
     * {@link HubValue} tree.
     *
     * @param value outgoing wire value
     * @param parentDepth enclosing container depth
     * @return {@code null} if valid, or a typed failure
     */
    private static BodyWriteResult.Failure validateOutgoingWireValue(WireValue value, int parentDepth) {
        if (value instanceof WireValue.Unbindable) {
            return new BodyWriteResult.Failure(
                    WireErrorCode.SERIALIZATION_FAILED, "Cannot serialize unbindable WireValue to MessagePack");
        }
        return validateOutgoingHubValue(((WireValue.Bound) value).value(), parentDepth);
    }

    /**
     * Recursively validates an outgoing {@link HubValue} for depth limit 64, integer range {@code [-2^63, 2^64-1]},
     * and exact finite {@code float64} representability of decimals.
     *
     * @param value outgoing Hub value
     * @param parentDepth enclosing container depth
     * @return {@code null} if valid, or a typed failure
     */
    private static BodyWriteResult.Failure validateOutgoingHubValue(HubValue value, int parentDepth) {
        return switch (value) {
            case HubValue.Null _, HubValue.Bool _, HubValue.Text _, HubValue.Binary _ -> null;
            case HubValue.Int intVal -> {
                BigInteger bi = intVal.value();
                if (bi.compareTo(MIN_INT64) < 0 || bi.compareTo(MAX_UINT64) > 0) {
                    yield new BodyWriteResult.Failure(
                            WireErrorCode.VALUE_LIMIT_EXCEEDED,
                            "Integer exceeds MessagePack signed/unsigned 64-bit range");
                }
                yield null;
            }
            case HubValue.Decimal decVal -> {
                BigDecimal bd = decVal.value();
                double d = bd.doubleValue();
                if (!Double.isFinite(d) || BigDecimal.valueOf(d).compareTo(bd) != 0) {
                    yield new BodyWriteResult.Failure(
                            WireErrorCode.VALUE_LIMIT_EXCEEDED,
                            "Decimal cannot be represented losslessly as a finite MessagePack float64");
                }
                yield null;
            }
            case HubValue.Sequence seq -> {
                int depth = parentDepth + 1;
                if (depth > MAX_DEPTH) {
                    yield new BodyWriteResult.Failure(
                            WireErrorCode.DEPTH_EXCEEDED,
                            "Outbound MessagePack container nesting exceeded maximum depth of 64");
                }
                for (HubValue child : seq.values()) {
                    BodyWriteResult.Failure f = validateOutgoingHubValue(child, depth);
                    if (f != null) {
                        yield f;
                    }
                }
                yield null;
            }
            case HubValue.ObjectValue obj -> {
                int depth = parentDepth + 1;
                if (depth > MAX_DEPTH) {
                    yield new BodyWriteResult.Failure(
                            WireErrorCode.DEPTH_EXCEEDED,
                            "Outbound MessagePack container nesting exceeded maximum depth of 64");
                }
                for (HubValue child : obj.fields().values()) {
                    BodyWriteResult.Failure f = validateOutgoingHubValue(child, depth);
                    if (f != null) {
                        yield f;
                    }
                }
                yield null;
            }
        };
    }

    /**
     * Writes a pre-validated {@link WireMessage} into {@code packer} in canonical SR-WIRE binary slot order.
     *
     * @param packer active MessagePack packer
     * @param message pre-validated wire message
     * @throws IOException if packing or byte-budget enforcement fails
     */
    private static void writeMessage(MessagePacker packer, WireMessage message) throws IOException {
        switch (message) {
            case WireMessage.Invocation inv -> {
                packer.packArrayHeader(6);
                packer.packInt(1);
                writeHeaders(packer, inv.headers());
                if (inv.invocationId().isPresent()) {
                    packer.packString(inv.invocationId().get());
                } else {
                    packer.packNil();
                }
                packer.packString(inv.target());
                writeArguments(packer, inv.arguments());
                writeStreamIds(packer, inv.streamIds());
            }
            case WireMessage.StreamItem si -> {
                packer.packArrayHeader(4);
                packer.packInt(2);
                writeHeaders(packer, si.headers());
                packer.packString(si.invocationId());
                writeHubValue(packer, si.item().toHubValue());
            }
            case WireMessage.Completion comp -> {
                switch (comp.outcome()) {
                    case WireMessage.Completion.Outcome.Error err -> {
                        packer.packArrayHeader(5);
                        packer.packInt(3);
                        writeHeaders(packer, comp.headers());
                        packer.packString(comp.invocationId());
                        packer.packInt(COMPLETION_ERROR);
                        packer.packString(err.error());
                    }
                    case WireMessage.Completion.Outcome.VoidResult _ -> {
                        packer.packArrayHeader(4);
                        packer.packInt(3);
                        writeHeaders(packer, comp.headers());
                        packer.packString(comp.invocationId());
                        packer.packInt(COMPLETION_VOID);
                    }
                    case WireMessage.Completion.Outcome.Result res -> {
                        packer.packArrayHeader(5);
                        packer.packInt(3);
                        writeHeaders(packer, comp.headers());
                        packer.packString(comp.invocationId());
                        packer.packInt(COMPLETION_RESULT);
                        writeHubValue(packer, res.value().toHubValue());
                    }
                }
            }
            case WireMessage.StreamInvocation sinv -> {
                packer.packArrayHeader(6);
                packer.packInt(4);
                writeHeaders(packer, sinv.headers());
                packer.packString(sinv.invocationId());
                packer.packString(sinv.target());
                writeArguments(packer, sinv.arguments());
                writeStreamIds(packer, sinv.streamIds());
            }
            case WireMessage.CancelInvocation cancel -> {
                packer.packArrayHeader(3);
                packer.packInt(5);
                writeHeaders(packer, cancel.headers());
                packer.packString(cancel.invocationId());
            }
            case WireMessage.Ping _ -> {
                packer.packArrayHeader(1);
                packer.packInt(6);
            }
            case WireMessage.Close close -> {
                packer.packArrayHeader(3);
                packer.packInt(7);
                if (close.error().isPresent()) {
                    packer.packString(close.error().get());
                } else {
                    packer.packNil();
                }
                packer.packBoolean(close.allowReconnect());
            }
            case WireMessage.Ack ack -> {
                packer.packArrayHeader(2);
                packer.packInt(8);
                packer.packLong(ack.sequenceId());
            }
            case WireMessage.Sequence seq -> {
                packer.packArrayHeader(2);
                packer.packInt(9);
                packer.packLong(seq.sequenceId());
            }
        }
    }

    /**
     * Writes an ordered headers map into {@code packer}.
     *
     * @param packer active MessagePack packer
     * @param headers validated headers map
     * @throws IOException if packing fails
     */
    private static void writeHeaders(MessagePacker packer, Map<String, String> headers) throws IOException {
        packer.packMapHeader(headers.size());
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            packer.packString(entry.getKey());
            packer.packString(entry.getValue());
        }
    }

    /**
     * Writes an ordered list of pre-validated {@link WireValue} invocation arguments.
     *
     * @param packer active MessagePack packer
     * @param arguments positional invocation arguments
     * @throws IOException if packing fails
     */
    private static void writeArguments(MessagePacker packer, List<WireValue> arguments) throws IOException {
        packer.packArrayHeader(arguments.size());
        for (WireValue arg : arguments) {
            writeHubValue(packer, arg.toHubValue());
        }
    }

    /**
     * Writes an ordered list of upload stream identifiers.
     *
     * @param packer active MessagePack packer
     * @param streamIds upload stream identifiers
     * @throws IOException if packing fails
     */
    private static void writeStreamIds(MessagePacker packer, List<String> streamIds) throws IOException {
        packer.packArrayHeader(streamIds.size());
        for (String streamId : streamIds) {
            packer.packString(streamId);
        }
    }

    /**
     * Writes a pre-validated {@link HubValue} recursively into {@code packer}.
     *
     * @param packer active MessagePack packer
     * @param value validated Hub value
     * @throws IOException if packing fails
     */
    private static void writeHubValue(MessagePacker packer, HubValue value) throws IOException {
        switch (value) {
            case HubValue.Null _ -> packer.packNil();
            case HubValue.Bool bool -> packer.packBoolean(bool.value());
            case HubValue.Text text -> packer.packString(text.value());
            case HubValue.Int intVal -> packer.packBigInteger(intVal.value());
            case HubValue.Decimal decVal -> packer.packDouble(decVal.value().doubleValue());
            case HubValue.Binary bin -> {
                byte[] bytes = bin.value();
                packer.packBinaryHeader(bytes.length);
                packer.writePayload(bytes);
            }
            case HubValue.Sequence seq -> {
                List<HubValue> values = seq.values();
                packer.packArrayHeader(values.size());
                for (HubValue child : values) {
                    writeHubValue(packer, child);
                }
            }
            case HubValue.ObjectValue obj -> {
                Map<String, HubValue> fields = obj.fields();
                packer.packMapHeader(fields.size());
                for (Map.Entry<String, HubValue> entry : fields.entrySet()) {
                    packer.packString(entry.getKey());
                    writeHubValue(packer, entry.getValue());
                }
            }
        }
    }

    /**
     * Checks that every UTF-16 code unit in {@code text} belongs to a valid Unicode scalar value (no lone surrogates).
     *
     * @param text decoded Java string
     * @return {@code true} if all code units form valid Unicode scalar values
     */
    private static boolean hasOnlyUnicodeScalars(String text) {
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= len || !Character.isLowSurrogate(text.charAt(i + 1))) {
                    return false;
                }
                i++;
            } else if (Character.isLowSurrogate(c)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Internal exception signaling a typed wire failure with a safe, redacted diagnostic message.
     */
    private static final class WireFailureException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final WireErrorCode code;
        private final String safeDetail;

        /**
         * Creates a wire failure exception carrying a typed error code and redacted diagnostic message.
         *
         * @param code typed wire error code
         * @param safeDetail safe diagnostic message omitting peer payloads
         */
        private WireFailureException(WireErrorCode code, String safeDetail) {
            super(safeDetail, null, false, false);
            this.code = code;
            this.safeDetail = safeDetail;
        }
    }

    /**
     * Internal I/O exception thrown immediately when outbound serialization exceeds {@code maxBodyBytes}.
     */
    private static final class BodyLimitExceededException extends IOException {
        private static final long serialVersionUID = 1L;

        /**
         * Creates a stackless body-limit exception for bounded serialization aborts.
         */
        private BodyLimitExceededException() {
            super("MessagePack body byte limit exceeded");
        }
    }

    /**
     * Bounded in-memory {@link OutputStream} enforcing a strict ceiling on written bytes before growing its array.
     */
    private static final class BoundedByteArrayOutputStream extends OutputStream {
        private final int maxBytes;
        private byte[] buf;
        private int count;

        /**
         * Creates a bounded byte array output stream capped at {@code maxBytes}.
         *
         * @param maxBytes maximum permitted output length in bytes
         */
        private BoundedByteArrayOutputStream(int maxBytes) {
            this.maxBytes = maxBytes;
            this.buf = new byte[Math.min(maxBytes, 256)];
        }

        /**
         * Writes a single byte if within the configured byte budget.
         *
         * @param b byte value to write
         * @throws BodyLimitExceededException if writing this byte would exceed {@code maxBytes}
         */
        @Override
        public void write(int b) throws IOException {
            if (count >= maxBytes) {
                throw new BodyLimitExceededException();
            }
            ensureCapacity(count + 1);
            buf[count++] = (byte) b;
        }

        /**
         * Writes a byte range if within the configured byte budget.
         *
         * @param b source byte array
         * @param off start offset in {@code b}
         * @param len number of bytes to write
         * @throws BodyLimitExceededException if writing {@code len} bytes would exceed {@code maxBytes}
         */
        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            Objects.checkFromIndexSize(off, len, b.length);
            if (len == 0) {
                return;
            }
            if ((long) count + len > maxBytes) {
                throw new BodyLimitExceededException();
            }
            ensureCapacity(count + len);
            System.arraycopy(b, off, buf, count, len);
            count += len;
        }

        /**
         * Returns the number of bytes written so far.
         *
         * @return current written byte count
         */
        private int size() {
            return count;
        }

        /**
         * Returns a trimmed byte array containing all written bytes.
         *
         * @return exact copy of written bytes
         */
        private byte[] toByteArray() {
            return Arrays.copyOf(buf, count);
        }

        /**
         * Grows the internal byte buffer up to at most {@code maxBytes}.
         *
         * @param minCapacity minimum required capacity
         */
        private void ensureCapacity(int minCapacity) {
            if (minCapacity <= buf.length) {
                return;
            }
            int doubled = buf.length << 1;
            int nextCap = doubled > 0 ? Math.max(minCapacity, doubled) : minCapacity;
            buf = Arrays.copyOf(buf, Math.min(maxBytes, nextCap));
        }
    }
}
