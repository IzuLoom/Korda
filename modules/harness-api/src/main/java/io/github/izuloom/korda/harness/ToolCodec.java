package io.github.izuloom.korda.harness;

/**
 * Strict schema-pinned JSON codec converting immutable tool input or output values across the model boundary.
 *
 * <p>Implementations validate both {@link #decode(String)} and {@link #encode(Object)} against the pinned
 * local schema without resolving remote schemas, returning no partially valid value. Arguments are bounded
 * to 64 KiB, depth 32, and unique object keys while preserving absent, empty, and null distinctly.
 *
 * @param <T> immutable Java value type decoded and encoded by this codec
 */
public interface ToolCodec<T> {
    /**
     * Returns the pinned local JSON Schema declaration describing {@code T}.
     *
     * @return non-blank UTF-8 JSON Schema document
     */
    String schemaJson();

    /**
     * Returns the lowercase 64-character SHA-256 hex digest of the exact UTF-8 {@link #schemaJson()}.
     *
     * @return lowercase SHA-256 schema digest
     */
    String schemaDigest();

    /**
     * Parses and validates strict JSON against the pinned schema into an immutable value.
     *
     * @param json strict UTF-8 JSON representation
     * @return validated immutable decoded value
     */
    T decode(String json);

    /**
     * Validates and serializes an immutable value into strict JSON conforming to the pinned schema.
     *
     * @param value immutable value to serialize
     * @return validated UTF-8 JSON representation
     */
    String encode(T value);
}
