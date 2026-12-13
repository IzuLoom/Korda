package io.github.izuloom.korda.mxc.dev;

import io.github.izuloom.korda.mxc.config.ContainerRequest;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Typed development one-shot authoring. Its exact serialized version is fixed to 1.1.0-alpha.
 * Instances are immutable.
 *
 * @param common All typed Linux-common stable authoring fields, re-encoded under Dev rather than
 *     embedding version 1.0.0.
 * @param test Optional exact Dev test feature.
 */
public record DevContainerRequest(ContainerRequest common, Optional<TestFeature> test) {
  /**
   * Creates a typed Dev request with the supplied common fields and test feature.
   *
   * @param common All typed Linux-common stable authoring fields, re-encoded under Dev rather than
   *     embedding version 1.0.0.
   * @param test Optional exact Dev test feature.
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   */
  public DevContainerRequest(ContainerRequest common, Optional<TestFeature> test) {
    Objects.requireNonNull(common, "common");
    Objects.requireNonNull(test, "test");

    this.common = common;
    this.test = test;
  }

  /**
   * {@return all typed Linux-common stable authoring fields, re-encoded under Dev rather than
   * embedding version 1.0.0}
   */
  public ContainerRequest common() {
    return common;
  }

  /**
   * {@return optional exact Dev test feature}
   */
  public Optional<TestFeature> test() {
    return test;
  }

  /**
   * Compares this value to another for structural equality.
   *
   * @param other the object to compare, which may be {@code null}
   * @return {@code true} when the other object has the same value
   */
  public boolean equals(@Nullable Object other) {
    return other instanceof DevContainerRequest that
        && Objects.equals(this.common, that.common)
        && Objects.equals(this.test, that.test);
  }

  /**
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
   */
  public int hashCode() {
    return Objects.hash(common, test);
  }

  /**
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "DevContainerRequest[redacted]";
  }

  /**
   * Creates a Dev request with omitted TestFeature.
   *
   * @param common Stable-shaped common authoring value.
   * @return a Dev request with omitted TestFeature
   * @throws NullPointerException if {@code common} is {@code null}
   */
  public static DevContainerRequest of(ContainerRequest common) {
    return new DevContainerRequest(common, Optional.empty());
  }

  /**
   * Returns a new typed Dev request retaining all common fields.
   *
   * @param test Explicit development feature.
   * @return a new Dev request with the specified test feature
   * @throws NullPointerException if {@code test} is {@code null}
   */
  public DevContainerRequest withTest(TestFeature test) {
    return new DevContainerRequest(common, Optional.of(Objects.requireNonNull(test)));
  }

  /**
   * Returns 1.1.0-alpha; the JSON document itself still cannot grant experimental permission.
   *
   * @return 1.1.0-alpha
   */
  public String contractVersion() {
    return "1.1.0-alpha";
  }

  /**
   * Serializes complete common fields plus optional TestFeature under exact version 1.1.0-alpha.
   *
   * @return an exact request containing the serialized Dev document
   */
  public ExactRequest toExactRequest() {
    return ExactRequest.of(
        io.github.izuloom.korda.mxc.internal.json.RequestWriter.write(
            common, "1.1.0-alpha", test.map(v -> v.message())));
  }
}
