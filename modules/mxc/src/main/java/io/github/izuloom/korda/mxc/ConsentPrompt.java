package io.github.izuloom.korda.mxc;

import io.github.izuloom.korda.mxc.internal.json.Values;
import java.net.URI;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Complete canonical native consent resource, copied before callback lifetime ends. resourceVersion
 * must be 0..4294967295. URI and messages are immutable non-null values; no UI or browser action
 * occurs.
 *
 * @param resourceVersion Unsigned 32-bit canonical resource version.
 * @param locale Native canonical locale identifier.
 * @param title Canonical title message.
 * @param body Canonical body message.
 * @param affirmativeLabel Canonical yes label.
 * @param negativeLabel Canonical no label.
 * @param learnMoreLabel Canonical information link label.
 * @param learnMoreUrl Canonical information URL; the SDK never opens it automatically.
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
   * resourceVersion must be 0..4294967295. URI and messages are immutable non-null values; no UI or
   * browser action occurs.
   *
   * @param resourceVersion Unsigned 32-bit canonical resource version.
   * @param locale Native canonical locale identifier.
   * @param title Canonical title message.
   * @param body Canonical body message.
   * @param affirmativeLabel Canonical yes label.
   * @param negativeLabel Canonical no label.
   * @param learnMoreLabel Canonical information link label.
   * @param learnMoreUrl Canonical information URL; the SDK never opens it automatically.
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   * @throws IllegalArgumentException if the resource version does not fit an unsigned 32-bit value
   *     or the locale or learn-more URI has invalid text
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
   * {@return unsigned 32-bit canonical resource version}
   */
  public long resourceVersion() {
    return resourceVersion;
  }

  /**
   * {@return native canonical locale identifier}
   */
  public String locale() {
    return locale;
  }

  /**
   * {@return canonical title message}
   */
  public ConsentMessage title() {
    return title;
  }

  /**
   * {@return canonical body message}
   */
  public ConsentMessage body() {
    return body;
  }

  /**
   * {@return canonical yes label}
   */
  public ConsentMessage affirmativeLabel() {
    return affirmativeLabel;
  }

  /**
   * {@return canonical no label}
   */
  public ConsentMessage negativeLabel() {
    return negativeLabel;
  }

  /**
   * {@return canonical information link label}
   */
  public ConsentMessage learnMoreLabel() {
    return learnMoreLabel;
  }

  /**
   * Canonical information URL; the SDK never opens it automatically.
   *
   * @return canonical information URL
   */
  public URI learnMoreUrl() {
    return learnMoreUrl;
  }

  /**
   * Compares this value to another for structural equality.
   *
   * @param other the object to compare, which may be {@code null}
   * @return {@code true} when the other object has the same value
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
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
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
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "ConsentPrompt[redacted]";
  }
}
