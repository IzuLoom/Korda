package io.github.izuloom.korda.mxc.dev;

import io.github.izuloom.korda.mxc.config.ContainerRequest;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Typed development one-shot authoring. Its exact serialized version is fixed to 1.1.0-alpha.
 * Validation: Non-null and immutable-value rules apply. Values own defensive immutable copies;
 * byte-array inputs and outputs are cloned. Collections preserve order, reject null members and are
 * unmodifiable. No native resource is retained. Immutable values may be freely shared across
 * threads.
 *
 * @param common All typed Linux-common stable authoring fields, re-encoded under Dev rather than
 *     embedding version 1.0.0. Returns the immutable component without native access.
 * @param test Optional exact Dev test feature. Returns the immutable component without native
 *     access.
 */
public record DevContainerRequest(ContainerRequest common, Optional<TestFeature> test) {
  /**
   * Creates an immutable value. Non-null and immutable-value rules apply. Values own defensive
   * immutable copies; byte-array inputs and outputs are cloned. Collections preserve order, reject
   * null members and are unmodifiable. No native resource is retained. Immutable values may be
   * freely shared across threads.
   *
   * @param common All typed Linux-common stable authoring fields, re-encoded under Dev rather than
   *     embedding version 1.0.0.
   * @param test Optional exact Dev test feature.
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public DevContainerRequest(ContainerRequest common, Optional<TestFeature> test) {
    Objects.requireNonNull(common, "common");
    Objects.requireNonNull(test, "test");

    this.common = common;
    this.test = test;
  }

  /**
   * All typed Linux-common stable authoring fields, re-encoded under Dev rather than embedding
   * version 1.0.0. Returns the immutable component without native access. Values own defensive
   * immutable copies; byte-array inputs and outputs are cloned. Collections preserve order, reject
   * null members and are unmodifiable. No native resource is retained. Immutable values may be
   * freely shared across threads.
   *
   * @return the observed result described above
   */
  public ContainerRequest common() {
    return common;
  }

  /**
   * Optional exact Dev test feature. Returns the immutable component without native access. Values
   * own defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve
   * order, reject null members and are unmodifiable. No native resource is retained. Immutable
   * values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public Optional<TestFeature> test() {
    return test;
  }

  /**
   * Uses structural value equality; arrays compare by content. Null and another type compare false.
   * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
   * preserve order, reject null members and are unmodifiable. No native resource is retained.
   * Immutable values may be freely shared across threads.
   *
   * @param other Compared object, including null.
   * @return the value described above
   */
  public boolean equals(@Nullable Object other) {
    return other instanceof DevContainerRequest that
        && Objects.equals(this.common, that.common)
        && Objects.equals(this.test, that.test);
  }

  /**
   * Returns the structural hash corresponding to equals, using array content where applicable.
   * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
   * preserve order, reject null members and are unmodifiable. No native resource is retained.
   * Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public int hashCode() {
    return Objects.hash(common, test);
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
    return "DevContainerRequest[redacted]";
  }

  /**
   * Creates a Dev request with omitted TestFeature. Values own defensive immutable copies;
   * byte-array inputs and outputs are cloned. Collections preserve order, reject null members and
   * are unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @param common Stable-shaped common authoring value.
   * @return the observed result described above
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public static DevContainerRequest of(ContainerRequest common) {
    return new DevContainerRequest(common, Optional.empty());
  }

  /**
   * Returns a new typed Dev request retaining all common fields. Values own defensive immutable
   * copies; byte-array inputs and outputs are cloned. Collections preserve order, reject null
   * members and are unmodifiable. No native resource is retained. Immutable values may be freely
   * shared across threads.
   *
   * @param test Explicit development feature.
   * @return the observed result described above
   * @throws NullPointerException if a non-null argument or collection element is null
   */
  public DevContainerRequest withTest(TestFeature test) {
    return new DevContainerRequest(common, Optional.of(Objects.requireNonNull(test)));
  }

  /**
   * Returns 1.1.0-alpha; the JSON document itself still cannot grant experimental permission.
   * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
   * preserve order, reject null members and are unmodifiable. No native resource is retained.
   * Immutable values may be freely shared across threads.
   *
   * @return the value described above
   */
  public String contractVersion() {
    return "1.1.0-alpha";
  }

  /**
   * Serializes complete common fields plus optional TestFeature under exact version 1.1.0-alpha.
   * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
   * preserve order, reject null members and are unmodifiable. No native resource is retained.
   * Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public ExactRequest toExactRequest() {
    return ExactRequest.of(
        io.github.izuloom.korda.mxc.internal.json.RequestWriter.write(
            common, "1.1.0-alpha", test.map(v -> v.message())));
  }
}
