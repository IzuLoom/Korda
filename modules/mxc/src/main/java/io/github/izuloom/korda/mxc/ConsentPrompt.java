package io.github.izuloom.korda.mxc;

import io.github.izuloom.korda.mxc.internal.json.Values;
import java.net.URI;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Complete canonical native consent resource, copied before callback lifetime ends. Validation:
 * resourceVersion must be 0..4294967295. URI and messages are immutable non-null values; no UI or
 * browser action occurs. Values own defensive immutable copies; byte-array inputs and outputs are
 * cloned. Collections preserve order, reject null members and are unmodifiable. No native resource
 * is retained. Immutable values may be freely shared across threads.
 *
 * @param resourceVersion Unsigned 32-bit canonical resource version. Returns the immutable
 *     component without native access.
 * @param locale Native canonical locale identifier. Returns the immutable component without native
 *     access.
 * @param title Canonical title message. Returns the immutable component without native access.
 * @param body Canonical body message. Returns the immutable component without native access.
 * @param affirmativeLabel Canonical yes label. Returns the immutable component without native
 *     access.
 * @param negativeLabel Canonical no label. Returns the immutable component without native access.
 * @param learnMoreLabel Canonical information link label. Returns the immutable component without
 *     native access.
 * @param learnMoreUrl Canonical information URL; the SDK never opens it automatically. Returns the
 *     immutable component without native access.
 */
public record ConsentPrompt(
    long resourceVersion,
    String locale,
    ConsentMessage title,
    ConsentMessage body,
    ConsentMessage affirmativeLabel,
    ConsentMessage negativeLabel,
    ConsentMessage learnMoreLabel,
    URI learnMoreUrl) {
  /**
   * Creates an immutable value. resourceVersion must be 0..4294967295. URI and messages are
   * immutable non-null values; no UI or browser action occurs. Values own defensive immutable
   * copies; byte-array inputs and outputs are cloned. Collections preserve order, reject null
   * members and are unmodifiable. No native resource is retained. Immutable values may be freely
   * shared across threads.
   *
   * @param resourceVersion Unsigned 32-bit canonical resource version.
   * @param locale Native canonical locale identifier.
   * @param title Canonical title message.
   * @param body Canonical body message.
   * @param affirmativeLabel Canonical yes label.
   * @param negativeLabel Canonical no label.
   * @param learnMoreLabel Canonical information link label.
   * @param learnMoreUrl Canonical information URL; the SDK never opens it automatically.
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public ConsentPrompt(
      long resourceVersion,
      String locale,
      ConsentMessage title,
      ConsentMessage body,
      ConsentMessage affirmativeLabel,
      ConsentMessage negativeLabel,
      ConsentMessage learnMoreLabel,
      URI learnMoreUrl) {
    Objects.requireNonNull(locale, "locale");
    Objects.requireNonNull(title, "title");
    Objects.requireNonNull(body, "body");
    Objects.requireNonNull(affirmativeLabel, "affirmativeLabel");
    Objects.requireNonNull(negativeLabel, "negativeLabel");
    Objects.requireNonNull(learnMoreLabel, "learnMoreLabel");
    Objects.requireNonNull(learnMoreUrl, "learnMoreUrl");
    if (resourceVersion < 0 || resourceVersion > 4294967295L)
      throw new IllegalArgumentException("resourceVersion outside uint32");
    Values.text(locale, false, false);
    Values.text(learnMoreUrl.toString(), false, false);
    this.resourceVersion = resourceVersion;
    this.locale = locale;
    this.title = title;
    this.body = body;
    this.affirmativeLabel = affirmativeLabel;
    this.negativeLabel = negativeLabel;
    this.learnMoreLabel = learnMoreLabel;
    this.learnMoreUrl = learnMoreUrl;
  }

  /**
   * Unsigned 32-bit canonical resource version. Returns the immutable component without native
   * access. Values own defensive immutable copies; byte-array inputs and outputs are cloned.
   * Collections preserve order, reject null members and are unmodifiable. No native resource is
   * retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public long resourceVersion() {
    return resourceVersion;
  }

  /**
   * Native canonical locale identifier. Returns the immutable component without native access.
   * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
   * preserve order, reject null members and are unmodifiable. No native resource is retained.
   * Immutable values may be freely shared across threads.
   *
   * @return the value described above
   */
  public String locale() {
    return locale;
  }

  /**
   * Canonical title message. Returns the immutable component without native access. Values own
   * defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve
   * order, reject null members and are unmodifiable. No native resource is retained. Immutable
   * values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public ConsentMessage title() {
    return title;
  }

  /**
   * Canonical body message. Returns the immutable component without native access. Values own
   * defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve
   * order, reject null members and are unmodifiable. No native resource is retained. Immutable
   * values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public ConsentMessage body() {
    return body;
  }

  /**
   * Canonical yes label. Returns the immutable component without native access. Values own
   * defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve
   * order, reject null members and are unmodifiable. No native resource is retained. Immutable
   * values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public ConsentMessage affirmativeLabel() {
    return affirmativeLabel;
  }

  /**
   * Canonical no label. Returns the immutable component without native access. Values own defensive
   * immutable copies; byte-array inputs and outputs are cloned. Collections preserve order, reject
   * null members and are unmodifiable. No native resource is retained. Immutable values may be
   * freely shared across threads.
   *
   * @return the observed result described above
   */
  public ConsentMessage negativeLabel() {
    return negativeLabel;
  }

  /**
   * Canonical information link label. Returns the immutable component without native access. Values
   * own defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve
   * order, reject null members and are unmodifiable. No native resource is retained. Immutable
   * values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public ConsentMessage learnMoreLabel() {
    return learnMoreLabel;
  }

  /**
   * Canonical information URL; the SDK never opens it automatically. Returns the immutable
   * component without native access. Values own defensive immutable copies; byte-array inputs and
   * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
   * native resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public URI learnMoreUrl() {
    return learnMoreUrl;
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
    return other instanceof ConsentPrompt that
        && this.resourceVersion == that.resourceVersion
        && Objects.equals(this.locale, that.locale)
        && Objects.equals(this.title, that.title)
        && Objects.equals(this.body, that.body)
        && Objects.equals(this.affirmativeLabel, that.affirmativeLabel)
        && Objects.equals(this.negativeLabel, that.negativeLabel)
        && Objects.equals(this.learnMoreLabel, that.learnMoreLabel)
        && Objects.equals(this.learnMoreUrl, that.learnMoreUrl);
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
    return Objects.hash(
        resourceVersion,
        locale,
        title,
        body,
        affirmativeLabel,
        negativeLabel,
        learnMoreLabel,
        learnMoreUrl);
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
    return "ConsentPrompt[redacted]";
  }
}
