package io.github.izuloom.korda.mxc.dev;

import io.github.izuloom.korda.mxc.config.ContainerRequest;
import io.github.izuloom.korda.mxc.config.JsonValue;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Validated immutable complete exact JSON request; it preserves the original supplied document text
 * and registered version. Validation: Reject malformed Unicode/JSON, duplicate object keys, unknown
 * or non-string versions, unregistered versions, unknown closed-contract fields and structural
 * mismatches. Enforce 1048576 UTF-8 bytes for the complete request, depth 64, string size 1048576
 * bytes and number token length 1024. Structural acceptance does not authorize execution: Linux
 * scope and UI preflight run before native semantic checks. Values own defensive immutable copies;
 * byte-array inputs and outputs are cloned. Collections preserve order, reject null members and are
 * unmodifiable. No native resource is retained. Immutable values may be freely shared across
 * threads.
 */
public final class ExactRequest {
  /**
   * Returns true only for another ExactRequest with equal stored json() text and equal registered
   * version(). Whitespace, object-key order and numeric spelling differences in original JSON text
   * remain significant; parsed JSON equivalence is not used. Null and another type compare false.
   * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
   * preserve order, reject null members and are unmodifiable. No native resource is retained.
   * Immutable values may be freely shared across threads.
   *
   * @param other Compared object, including null.
   * @return the value described above
   */
  public boolean equals(@Nullable Object other) {
    return other instanceof ExactRequest value
        && json.equals(value.json)
        && version.equals(value.version);
  }

  /**
   * Returns Objects.hash(json(), version()), consistent with exact stored document-text and
   * registered-version equality. Values own defensive immutable copies; byte-array inputs and
   * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
   * native resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public int hashCode() {
    return Objects.hash(json, version);
  }

  /**
   * Returns a diagnostic type/shape summary without environment values, input/output bytes, JSON
   * contents or raw native messages. Values own defensive immutable copies; byte-array inputs and
   * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
   * native resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the value described above
   */
  public String toString() {
    return "ExactRequest[redacted]";
  }

  /**
   * Parses and structurally validates against registered 0.9.0-alpha, 1.0.0 or 1.1.0-alpha,
   * preserving original text and absence/null distinctions. Explicit null is accepted only where
   * the exact Schema permits it; malformed input or exceeded JSON budgets throws
   * IllegalArgumentException. Scope/UI execution rejection is separate from structural authoring.
   * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
   * preserve order, reject null members and are unmodifiable. No native resource is retained.
   * Immutable values may be freely shared across threads.
   *
   * @param json One complete exact request document within the 1048576-byte UTF-8 limit.
   * @return the observed result described above
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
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
   * Creates an exact 1.0.0 request using the stable typed serializer. Values own defensive
   * immutable copies; byte-array inputs and outputs are cloned. Collections preserve order, reject
   * null members and are unmodifiable. No native resource is retained. Immutable values may be
   * freely shared across threads.
   *
   * @param request Typed stable common request.
   * @return the observed result described above
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public static ExactRequest from(ContainerRequest request) {
    return of(Objects.requireNonNull(request).toJson());
  }

  /**
   * Creates an exact 1.1.0-alpha request using the Dev typed serializer. Values own defensive
   * immutable copies; byte-array inputs and outputs are cloned. Collections preserve order, reject
   * null members and are unmodifiable. No native resource is retained. Immutable values may be
   * freely shared across threads.
   *
   * @param request Typed Dev common request.
   * @return the observed result described above
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public static ExactRequest from(DevContainerRequest request) {
    return Objects.requireNonNull(request).toExactRequest();
  }

  /**
   * Returns the preserved complete document text; callers must treat environment/policy content as
   * potentially sensitive. Values own defensive immutable copies; byte-array inputs and outputs are
   * cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the value described above
   */
  public String json() {
    return json;
  }

  /**
   * Returns the exact registered version read from the document. Values own defensive immutable
   * copies; byte-array inputs and outputs are cloned. Collections preserve order, reject null
   * members and are unmodifiable. No native resource is retained. Immutable values may be freely
   * shared across threads.
   *
   * @return the value described above
   */
  public String version() {
    return version;
  }

  private final String json;
  private final String version;

  private ExactRequest(String json, String version) {
    this.json = json;
    this.version = version;
  }
}
