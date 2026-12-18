package lab.raw;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure Java 27 MessagePack codec and SignalR base-128 length-prefix framer with zero external dependencies.
 * Implements strict binary prefix validation, bounded decoding, duplicate-key rejection, and SignalR
 * Hub message encoding/decoding for the raw peer and loopback relay.
 */
public final class RawMsgPack {
    /** Default SR-WIRE inbound maximum framed record size in bytes. */
    public static final int DEFAULT_MAX_FRAME_BYTES = 32_768;
    /** Maximum container nesting depth permitted during MessagePack decoding. */
    public static final int MAX_DEPTH = 64;
    /** Unsigned 64-bit upper bound used when encoding positive BigInteger values. */
    private static final BigInteger MAX_UINT64 = new BigInteger("18446744073709551615");

    /** Prevents instantiation of this utility class. */
    private RawMsgPack() {}

    /**
     * Representation of a MessagePack extension value preserving its type tag and payload bytes.
     *
     * @param type signed 8-bit MessagePack extension type code
     * @param data immutable copy of the extension payload bytes
     */
    public record ExtValue(byte type, byte[] data) {
        /**
         * Copies the extension payload to guarantee immutability.
         *
         * @param type signed extension type code
         * @param data extension payload bytes
         */
        public ExtValue {
            if (data == null) {
                throw new IllegalArgumentException("Extension payload must not be null");
            }
            data = data.clone();
        }

        /**
         * Returns a defensive copy of the extension payload bytes.
         *
         * @return copied extension payload bytes
         */
        @Override
        public byte[] data() {
            return data.clone();
        }
    }

    /**
     * Result of parsing a SignalR base-128 binary length prefix from an incremental byte buffer.
     *
     * @param complete true when a complete prefix was decoded; false when more bytes are needed
     * @param prefixLength number of bytes occupied by the varint prefix (1..5 when complete)
     * @param bodyLength declared payload length in bytes (non-negative when complete)
     */
    public record VarintResult(boolean complete, int prefixLength, long bodyLength) {}

    /**
     * Encodes a non-negative body length as the shortest SignalR unsigned base-128 varint prefix.
     *
     * @param length body length in bytes (0..Integer.MAX_VALUE)
     * @return encoded varint prefix bytes (1..5 bytes)
     * @throws IllegalArgumentException if length is negative
     */
    public static byte[] encodeVarint(int length) {
        if (length < 0) {
            throw new IllegalArgumentException("SignalR varint length must be non-negative: " + length);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(5);
        int value = length;
        do {
            int b = value & 0x7F;
            value >>>= 7;
            if (value != 0) {
                b |= 0x80;
            }
            out.write(b);
        } while (value != 0);
        return out.toByteArray();
    }

    /**
     * Parses a SignalR base-128 binary length prefix strictly according to SR-WIRE.
     * Rejects redundant zero groups, continued 5th bytes, overflow beyond 31-bit signed maximum,
     * and declared framed sizes exceeding {@code maxFrameBytes}.
     *
     * @param data buffer containing prefix bytes
     * @param offset start offset within {@code data}
     * @param available number of readable bytes starting at {@code offset}
     * @param maxFrameBytes maximum permitted total framed bytes (prefix + body), or {@code <= 0} for unbounded check
     * @param rejectRedundantZero true to enforce Java SR-WIRE rejection of non-minimal trailing zero groups
     * @return {@link VarintResult} indicating need-more-bytes or the decoded prefix and body lengths
     * @throws IllegalArgumentException if the prefix is malformed, overflows, or exceeds {@code maxFrameBytes}
     */
    public static VarintResult parseVarint(
            byte[] data,
            int offset,
            int available,
            int maxFrameBytes,
            boolean rejectRedundantZero) {
        long length = 0L;
        for (int i = 0; i < 5; i++) {
            if (i >= available) {
                return new VarintResult(false, 0, 0L);
            }
            int b = data[offset + i] & 0xFF;
            if (i == 4) {
                if ((b & 0x80) != 0) {
                    throw new IllegalArgumentException("SignalR binary varint exceeds 5 bytes");
                }
                if (b > 0x07) {
                    throw new IllegalArgumentException("SignalR binary varint fifth byte overflows 31-bit length: " + b);
                }
            }
            boolean hasMore = (b & 0x80) != 0;
            int group = b & 0x7F;
            if (!hasMore && i > 0 && group == 0 && rejectRedundantZero) {
                throw new IllegalArgumentException("SignalR binary varint contains redundant trailing zero group");
            }
            length |= ((long) group) << (7 * i);
            if (!hasMore) {
                int prefixLen = i + 1;
                if (maxFrameBytes > 0 && length + prefixLen > maxFrameBytes) {
                    throw new IllegalArgumentException(
                        "SignalR binary frame size " + (length + prefixLen) + " exceeds limit " + maxFrameBytes);
                }
                return new VarintResult(true, prefixLen, length);
            }
        }
        throw new IllegalArgumentException("SignalR binary varint exceeds 5 bytes");
    }

    /**
     * Prepends the shortest SignalR varint length prefix to an unframed MessagePack body.
     *
     * @param body unframed MessagePack body bytes
     * @return complete framed SignalR binary record
     */
    public static byte[] frame(byte[] body) {
        byte[] prefix = encodeVarint(body.length);
        byte[] framed = new byte[prefix.length + body.length];
        System.arraycopy(prefix, 0, framed, 0, prefix.length);
        System.arraycopy(body, 0, framed, prefix.length, body.length);
        return framed;
    }

    /**
     * Encodes a Java value tree into unframed MessagePack bytes using shortest canonical representations.
     *
     * @param value Java value (null, Boolean, Integer, Long, BigInteger, Float, Double, String, byte[], List, Map, ExtValue)
     * @return unframed MessagePack bytes
     */
    public static byte[] encode(Object value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(64);
        writeValue(value, out);
        return out.toByteArray();
    }

    /**
     * Encodes a Java value tree and prepends its SignalR base-128 length prefix.
     *
     * @param value root MessagePack value (typically a SignalR array)
     * @return framed SignalR binary bytes
     */
    public static byte[] encodeFramed(Object value) {
        return frame(encode(value));
    }

    /**
     * Decodes a single complete unframed MessagePack value strictly, rejecting trailing bytes,
     * reserved byte 0xC1, invalid UTF-8, duplicate map keys, non-string map keys, or excessive nesting.
     *
     * @param bytes unframed MessagePack payload
     * @return decoded Java object
     * @throws IllegalArgumentException if the payload is malformed, truncated, or has trailing bytes
     */
    public static Object decode(byte[] bytes) {
        return decode(bytes, 0, bytes.length);
    }

    /**
     * Decodes a single complete unframed MessagePack value from a slice of a byte array.
     *
     * @param bytes source buffer
     * @param offset start offset
     * @param length slice length in bytes
     * @return decoded Java object
     * @throws IllegalArgumentException if the slice is malformed, truncated, or has trailing bytes
     */
    public static Object decode(byte[] bytes, int offset, int length) {
        if (bytes == null || offset < 0 || length <= 0 || offset + length > bytes.length) {
            throw new IllegalArgumentException("Empty or out-of-bounds MessagePack slice");
        }
        Decoder decoder = new Decoder(bytes, offset, offset + length);
        Object value = decoder.readValue(0);
        if (decoder.pos != decoder.end) {
            throw new IllegalArgumentException(
                "Trailing bytes in MessagePack frame: " + (decoder.end - decoder.pos) + " unread");
        }
        return value;
    }

    /**
     * Decodes a framed SignalR binary message (varint prefix plus exactly one MessagePack root value).
     *
     * @param framed framed binary bytes
     * @param maxFrameBytes maximum allowed total frame length (or {@code <= 0} for unbounded)
     * @return decoded Java object
     * @throws IllegalArgumentException if the prefix or MessagePack body is invalid
     */
    public static Object decodeFramed(byte[] framed, int maxFrameBytes) {
        VarintResult vr = parseVarint(framed, 0, framed.length, maxFrameBytes, true);
        if (!vr.complete()) {
            throw new IllegalArgumentException("Truncated SignalR binary length prefix");
        }
        if (vr.bodyLength() == 0) {
            throw new IllegalArgumentException("Empty SignalR binary frame body");
        }
        if (vr.prefixLength() + vr.bodyLength() != framed.length) {
            throw new IllegalArgumentException(
                "Frame length mismatch: declared " + (vr.prefixLength() + vr.bodyLength()) + ", actual " + framed.length);
        }
        return decode(framed, vr.prefixLength(), (int) vr.bodyLength());
    }

    /**
     * Writes one Java value to a MessagePack output stream in minimal canonical form.
     *
     * @param value value to encode
     * @param out target byte stream
     */
    private static void writeValue(Object value, ByteArrayOutputStream out) {
        if (value == null) {
            out.write(0xC0);
        } else if (value instanceof Boolean b) {
            out.write(b ? 0xC3 : 0xC2);
        } else if (value instanceof Integer i) {
            writeLong(i.longValue(), out);
        } else if (value instanceof Long l) {
            writeLong(l, out);
        } else if (value instanceof BigInteger bi) {
            writeBigInteger(bi, out);
        } else if (value instanceof Float f) {
            if (!Float.isFinite(f)) {
                throw new IllegalArgumentException("Non-finite float in MessagePack: " + f);
            }
            int bits = Float.floatToRawIntBits(f);
            out.write(0xCA);
            writeInt32(bits, out);
        } else if (value instanceof Double d) {
            if (!Double.isFinite(d)) {
                throw new IllegalArgumentException("Non-finite double in MessagePack: " + d);
            }
            long bits = Double.doubleToRawLongBits(d);
            out.write(0xCB);
            writeInt64(bits, out);
        } else if (value instanceof String s) {
            byte[] utf8 = s.getBytes(StandardCharsets.UTF_8);
            int len = utf8.length;
            if (len <= 31) {
                out.write(0xA0 | len);
            } else if (len <= 0xFF) {
                out.write(0xD9);
                out.write(len);
            } else if (len <= 0xFFFF) {
                out.write(0xDA);
                writeUInt16(len, out);
            } else {
                out.write(0xDB);
                writeInt32(len, out);
            }
            out.writeBytes(utf8);
        } else if (value instanceof byte[] bin) {
            int len = bin.length;
            if (len <= 0xFF) {
                out.write(0xC4);
                out.write(len);
            } else if (len <= 0xFFFF) {
                out.write(0xC5);
                writeUInt16(len, out);
            } else {
                out.write(0xC6);
                writeInt32(len, out);
            }
            out.writeBytes(bin);
        } else if (value instanceof List<?> list) {
            int len = list.size();
            if (len <= 15) {
                out.write(0x90 | len);
            } else if (len <= 0xFFFF) {
                out.write(0xDC);
                writeUInt16(len, out);
            } else {
                out.write(0xDD);
                writeInt32(len, out);
            }
            for (Object item : list) {
                writeValue(item, out);
            }
        } else if (value instanceof Map<?, ?> map) {
            int len = map.size();
            if (len <= 15) {
                out.write(0x80 | len);
            } else if (len <= 0xFFFF) {
                out.write(0xDE);
                writeUInt16(len, out);
            } else {
                out.write(0xDF);
                writeInt32(len, out);
            }
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                writeValue(entry.getKey(), out);
                writeValue(entry.getValue(), out);
            }
        } else if (value instanceof ExtValue ext) {
            byte[] data = ext.data();
            int len = data.length;
            if (len == 1) {
                out.write(0xD4);
            } else if (len == 2) {
                out.write(0xD5);
            } else if (len == 4) {
                out.write(0xD6);
            } else if (len == 8) {
                out.write(0xD7);
            } else if (len == 16) {
                out.write(0xD8);
            } else if (len <= 0xFF) {
                out.write(0xC7);
                out.write(len);
            } else if (len <= 0xFFFF) {
                out.write(0xC8);
                writeUInt16(len, out);
            } else {
                out.write(0xC9);
                writeInt32(len, out);
            }
            out.write(ext.type() & 0xFF);
            out.writeBytes(data);
        } else {
            throw new IllegalArgumentException("Unsupported MessagePack value type: " + value.getClass().getName());
        }
    }

    /**
     * Writes a signed 64-bit integer using the shortest valid MessagePack integer format.
     *
     * @param v signed integer value
     * @param out target byte stream
     */
    private static void writeLong(long v, ByteArrayOutputStream out) {
        if (v >= 0) {
            if (v <= 0x7F) {
                out.write((int) v);
            } else if (v <= 0xFF) {
                out.write(0xCC);
                out.write((int) v);
            } else if (v <= 0xFFFF) {
                out.write(0xCD);
                writeUInt16((int) v, out);
            } else if (v <= 0xFFFFFFFFL) {
                out.write(0xCE);
                writeInt32((int) v, out);
            } else {
                out.write(0xCF);
                writeInt64(v, out);
            }
        } else {
            if (v >= -32) {
                out.write((int) (v & 0xFF));
            } else if (v >= Byte.MIN_VALUE) {
                out.write(0xD0);
                out.write((int) (v & 0xFF));
            } else if (v >= Short.MIN_VALUE) {
                out.write(0xD1);
                writeUInt16((int) (v & 0xFFFF), out);
            } else if (v >= Integer.MIN_VALUE) {
                out.write(0xD2);
                writeInt32((int) v, out);
            } else {
                out.write(0xD3);
                writeInt64(v, out);
            }
        }
    }

    /**
     * Writes a BigInteger within the signed int64 to unsigned uint64 range supported by MessagePack.
     *
     * @param bi arbitrary-precision integer value
     * @param out target byte stream
     */
    private static void writeBigInteger(BigInteger bi, ByteArrayOutputStream out) {
        if (bi.compareTo(BigInteger.valueOf(Long.MIN_VALUE)) >= 0
                && bi.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) <= 0) {
            writeLong(bi.longValueExact(), out);
        } else if (bi.signum() >= 0 && bi.compareTo(MAX_UINT64) <= 0) {
            out.write(0xCF);
            writeInt64(bi.longValue(), out);
        } else {
            throw new IllegalArgumentException("Integer out of MessagePack range: " + bi);
        }
    }

    /**
     * Writes an unsigned 16-bit big-endian integer to the output stream.
     *
     * @param v value whose low 16 bits are written
     * @param out target stream
     */
    private static void writeUInt16(int v, ByteArrayOutputStream out) {
        out.write((v >>> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    /**
     * Writes a 32-bit big-endian integer to the output stream.
     *
     * @param v 32-bit integer value
     * @param out target stream
     */
    private static void writeInt32(int v, ByteArrayOutputStream out) {
        out.write((v >>> 24) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    /**
     * Writes a 64-bit big-endian integer to the output stream.
     *
     * @param v 64-bit integer value
     * @param out target stream
     */
    private static void writeInt64(long v, ByteArrayOutputStream out) {
        writeInt32((int) (v >>> 32), out);
        writeInt32((int) v, out);
    }

    /** Bounded MessagePack binary decoder validating lengths, UTF-8, nesting, and duplicate map keys. */
    private static final class Decoder {
        /** Backing input buffer. */
        private final byte[] buf;
        /** Exclusive end index of readable bytes. */
        private final int end;
        /** Current read offset. */
        private int pos;

        /**
         * Creates a decoder reading from {@code buf[start..end)}.
         *
         * @param buf source array
         * @param start inclusive start offset
         * @param end exclusive end offset
         */
        private Decoder(byte[] buf, int start, int end) {
            this.buf = buf;
            this.pos = start;
            this.end = end;
        }

        /**
         * Reads the next MessagePack value while enforcing container depth and remaining-byte bounds.
         *
         * @param depth current nesting depth before entering a container
         * @return decoded Java value
         */
        private Object readValue(int depth) {
            int b = readU8();
            if (b <= 0x7F) {
                return (long) b;
            }
            if (b >= 0xE0) {
                return (long) (byte) b;
            }
            if ((b & 0xE0) == 0xA0) {
                return readString(b & 0x1F);
            }
            if ((b & 0xF0) == 0x90) {
                return readArray(b & 0x0F, depth + 1);
            }
            if ((b & 0xF0) == 0x80) {
                return readMap(b & 0x0F, depth + 1);
            }
            return switch (b) {
                case 0xC0 -> null;
                case 0xC1 -> throw new IllegalArgumentException("Reserved MessagePack format byte 0xC1");
                case 0xC2 -> Boolean.FALSE;
                case 0xC3 -> Boolean.TRUE;
                case 0xC4 -> readBinary(readU8());
                case 0xC5 -> readBinary(readU16());
                case 0xC6 -> readBinary(readLength32());
                case 0xC7 -> readExt(readU8());
                case 0xC8 -> readExt(readU16());
                case 0xC9 -> readExt(readLength32());
                case 0xCA -> Float.intBitsToFloat(readI32());
                case 0xCB -> Double.longBitsToDouble(readI64());
                case 0xCC -> (long) readU8();
                case 0xCD -> (long) readU16();
                case 0xCE -> Integer.toUnsignedLong(readI32());
                case 0xCF -> {
                    long raw = readI64();
                    yield raw >= 0 ? raw : new BigInteger(Long.toUnsignedString(raw));
                }
                case 0xD0 -> (long) (byte) readU8();
                case 0xD1 -> (long) (short) readU16();
                case 0xD2 -> (long) readI32();
                case 0xD3 -> readI64();
                case 0xD4 -> readExt(1);
                case 0xD5 -> readExt(2);
                case 0xD6 -> readExt(4);
                case 0xD7 -> readExt(8);
                case 0xD8 -> readExt(16);
                case 0xD9 -> readString(readU8());
                case 0xDA -> readString(readU16());
                case 0xDB -> readString(readLength32());
                case 0xDC -> readArray(readU16(), depth + 1);
                case 0xDD -> readArray(readLength32(), depth + 1);
                case 0xDE -> readMap(readU16(), depth + 1);
                case 0xDF -> readMap(readLength32(), depth + 1);
                default -> throw new IllegalArgumentException("Unexpected MessagePack marker: 0x" + Integer.toHexString(b));
            };
        }

        /**
         * Reads a MessagePack array after verifying nesting depth and remaining byte budget.
         *
         * @param count declared element count
         * @param depth nesting depth of this array
         * @return unmodifiable list of decoded elements
         */
        private List<Object> readArray(int count, int depth) {
            if (depth > MAX_DEPTH) {
                throw new IllegalArgumentException("MessagePack nesting depth exceeds limit " + MAX_DEPTH);
            }
            if (count > end - pos) {
                throw new IllegalArgumentException("MessagePack array count " + count + " exceeds remaining bytes " + (end - pos));
            }
            List<Object> list = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                list.add(readValue(depth));
            }
            return Collections.unmodifiableList(list);
        }

        /**
         * Reads a MessagePack map, enforcing string keys, no duplicate keys, depth, and remaining-byte bounds.
         *
         * @param count declared key-value pair count
         * @param depth nesting depth of this map
         * @return unmodifiable insertion-ordered map
         */
        private Map<String, Object> readMap(int count, int depth) {
            if (depth > MAX_DEPTH) {
                throw new IllegalArgumentException("MessagePack nesting depth exceeds limit " + MAX_DEPTH);
            }
            if ((long) count * 2L > end - pos) {
                throw new IllegalArgumentException("MessagePack map count " + count + " exceeds remaining bytes " + (end - pos));
            }
            Map<String, Object> map = new LinkedHashMap<>(count);
            for (int i = 0; i < count; i++) {
                Object rawKey = readValue(depth);
                if (!(rawKey instanceof String key)) {
                    throw new IllegalArgumentException("MessagePack map key must be a string");
                }
                if (map.containsKey(key)) {
                    throw new IllegalArgumentException("Duplicate MessagePack map key: '" + key + "'");
                }
                Object value = readValue(depth);
                map.put(key, value);
            }
            return Collections.unmodifiableMap(map);
        }

        /**
         * Reads a strict UTF-8 string of exact byte length.
         *
         * @param byteLen string byte length
         * @return decoded string
         */
        private String readString(int byteLen) {
            ensureRemaining(byteLen);
            byte[] slice = Arrays.copyOfRange(buf, pos, pos + byteLen);
            pos += byteLen;
            return RawJson.decodeStrictUtf8(slice);
        }

        /**
         * Reads a raw binary byte array of exact length.
         *
         * @param byteLen binary byte length
         * @return copied byte slice
         */
        private byte[] readBinary(int byteLen) {
            ensureRemaining(byteLen);
            byte[] slice = Arrays.copyOfRange(buf, pos, pos + byteLen);
            pos += byteLen;
            return slice;
        }

        /**
         * Reads a MessagePack extension type code and payload bytes.
         *
         * @param byteLen payload length in bytes
         * @return extension value wrapper
         */
        private ExtValue readExt(int byteLen) {
            ensureRemaining(byteLen + 1);
            byte type = (byte) readU8();
            byte[] payload = Arrays.copyOfRange(buf, pos, pos + byteLen);
            pos += byteLen;
            return new ExtValue(type, payload);
        }

        /**
         * Reads an unsigned 8-bit integer from the buffer.
         *
         * @return value in 0..255
         */
        private int readU8() {
            ensureRemaining(1);
            return buf[pos++] & 0xFF;
        }

        /**
         * Reads an unsigned 16-bit big-endian integer from the buffer.
         *
         * @return value in 0..65535
         */
        private int readU16() {
            ensureRemaining(2);
            int v = ((buf[pos] & 0xFF) << 8) | (buf[pos + 1] & 0xFF);
            pos += 2;
            return v;
        }

        /**
         * Reads a signed 32-bit big-endian integer from the buffer.
         *
         * @return 32-bit integer
         */
        private int readI32() {
            ensureRemaining(4);
            int v = ((buf[pos] & 0xFF) << 24)
                | ((buf[pos + 1] & 0xFF) << 16)
                | ((buf[pos + 2] & 0xFF) << 8)
                | (buf[pos + 3] & 0xFF);
            pos += 4;
            return v;
        }

        /**
         * Reads an unsigned 32-bit length and verifies it fits within signed 31-bit Java array indexing.
         *
         * @return validated non-negative length
         */
        private int readLength32() {
            long len = Integer.toUnsignedLong(readI32());
            if (len > end - pos) {
                throw new IllegalArgumentException("Declared MessagePack length " + len + " exceeds remaining bytes " + (end - pos));
            }
            return (int) len;
        }

        /**
         * Reads a signed 64-bit big-endian integer from the buffer.
         *
         * @return 64-bit integer
         */
        private long readI64() {
            ensureRemaining(8);
            long hi = Integer.toUnsignedLong(readI32());
            long lo = Integer.toUnsignedLong(readI32());
            return (hi << 32) | lo;
        }

        /**
         * Ensures at least {@code needed} unread bytes remain in the buffer.
         *
         * @param needed minimum required byte count
         */
        private void ensureRemaining(int needed) {
            if (needed < 0 || needed > end - pos) {
                throw new IllegalArgumentException(
                    "Truncated MessagePack input: needed " + needed + " bytes, remaining " + (end - pos));
            }
        }
    }
}
