package io.github.izuloom.korda.mxc.dev;

import io.github.izuloom.korda.mxc.config.ContainerRequest;
import io.github.izuloom.korda.mxc.config.JsonValue;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Validated immutable complete exact JSON request; it preserves the original supplied document text
 * and registered version. Reject malformed Unicode/JSON, duplicate object keys, unknown or
 * non-string versions, unregistered versions, unknown closed-contract fields and structural
 * mismatches. Enforce 1048576 UTF-8 bytes for the complete request, depth 64, string size 1048576
 * bytes and number token length 1024. Structural acceptance does not authorize execution: Linux
 * scope and UI preflight run before native semantic checks.
 */
public final class ExactRequest {
  /**
   * Compares this value to another for structural equality.
   *
   * @param other the object to compare, which may be {@code null}
   * @return {@code true} when the other object has the same value
   */
  public boolean equals(@Nullable Object other) {
    return other instanceof ExactRequest value
        && json.equals(value.json)
        && version.equals(value.version);
  }

  /**
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
   */
  public int hashCode() {
    return Objects.hash(json, version);
  }

  /**
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "ExactRequest[redacted]";
  }

  /**
   * Parses and structurally validates against registered 0.9.0-alpha, 1.0.0 or 1.1.0-alpha,
   * preserving original text and absence/null distinctions. Explicit null is accepted only where
   * the exact Schema permits it; malformed input or exceeded JSON budgets throws
   * IllegalArgumentException. Scope/UI execution rejection is separate from structural authoring.
   *
   * @param json One complete exact request document within the 1048576-byte UTF-8 limit.
   * @return the validated request retaining the original JSON text
   * @throws NullPointerException if {@code json} is {@code null}
   * @throws IllegalArgumentException if the document is malformed, exceeds the parsing limits or
   *     violates its declared schema
   */
  public static ExactRequest of(String json) {
    JsonValue parsed = io.github.izuloom.korda.mxc.internal.json.JsonSupport.parseRequest(json);
    if (!(parsed instanceof JsonValue.ObjectValue object))
      throw new IllegalArgumentException("Request must be an object");
    JsonValue tag = object.values().get("version");
    if (!(tag instanceof JsonValue.StringValue version))
      throw new IllegalArgumentException("Request version must be a string");
    io.github.izuloom.korda.mxc.dev.internal.schema.DevSchemaValidation.validate(
        object, version.value());
    return new ExactRequest(json, version.value());
  }

  /**
   * Creates an exact 1.0.0 request using the stable typed serializer.
   *
   * @param request Typed stable common request.
   * @return the exact request serialized from the typed request
   * @throws NullPointerException if {@code request} is {@code null}
   * @throws IllegalArgumentException if the serialized document violates its versioned schema or
   *     exceeds the parsing limits
   */
  public static ExactRequest from(ContainerRequest request) {
    return of(Objects.requireNonNull(request).toJson());
  }

  /**
   * Creates an exact 1.1.0-alpha request using the Dev typed serializer.
   *
   * @param request Typed Dev common request.
   * @return the exact request serialized from the typed request
   * @throws NullPointerException if {@code request} is {@code null}
   * @throws IllegalArgumentException if the serialized document violates its versioned schema or
   *     exceeds the parsing limits
   */
  public static ExactRequest from(DevContainerRequest request) {
    return Objects.requireNonNull(request).toExactRequest();
  }

  /**
   * Returns the preserved complete document text; callers must treat environment/policy content as
   * potentially sensitive.
   *
   * @return the preserved complete document text
   */
  public String json() {
    return json;
  }

  /**
   * {@return the exact registered version read from the document}
   */
  public String version() {
    return version;
  }

  private final String json;
  private final String version;

  /**
   * Stores an already validated exact request and its detected contract version.
   *
   * @param json the original complete JSON document
   * @param version the version read from the document
   */
  private ExactRequest(String json, String version) {
    this.json = json;
    this.version = version;
  }
}
