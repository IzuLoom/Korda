package io.github.izuloom.korda.mxc;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Immutable snapshot of bytes delivered to and retained by the SDK. Constructor and byte accessors
 * clone arrays; equality/hash use byte content. toString reports only counts, flags and outcome.
 * PTY capture preserves bytes received from the upstream bridge, whose unreported internal IO
 * failures cannot be detected or reconstructed through this ABI.
 */
public final class ExecutionResult {
  /**
   * Compares this value to another for structural equality. Array components compare by content.
   *
   * @param other the object to compare, which may be {@code null}
   * @return {@code true} when the other object has the same value
   */
  public boolean equals(@Nullable Object other) {
    return other instanceof ExecutionResult value
        && Objects.equals(outcome, value.outcome)
        && Arrays.equals(stdout, value.stdout)
        && Arrays.equals(stderr, value.stderr)
        && Objects.equals(warnings, value.warnings)
        && Objects.equals(outputMetadata, value.outputMetadata)
        && stdoutTruncated == value.stdoutTruncated
        && stderrTruncated == value.stderrTruncated;
  }

  /**
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
   */
  public int hashCode() {
    return Objects.hash(
        outcome,
        Arrays.hashCode(stdout),
        Arrays.hashCode(stderr),
        warnings,
        outputMetadata,
        stdoutTruncated,
        stderrTruncated);
  }

  /**
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "ExecutionResult[redacted]";
  }

  /**
   * Constructs a detached immutable result, defensively copying all arrays and collections.
   *
   * @param outcome Native terminal observation plus Java cause.
   * @param stdout Exact retained stdout bytes.
   * @param stderr Exact retained stderr bytes; empty for merged PTY output.
   * @param warnings Exact copied native warning strings; no structured warning taxonomy is
   *     invented.
   * @param outputMetadata Typed optional native output metadata.
   * @param stdoutTruncated True when the stdout retained prefix omitted bytes.
   * @param stderrTruncated True when the stderr retained prefix omitted bytes.
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   */
  public ExecutionResult(
      WaitResult outcome,
      byte[] stdout,
      byte[] stderr,
      List<String> warnings,
      Optional<ExecutionMetadata> outputMetadata,
      boolean stdoutTruncated,
      boolean stderrTruncated) {
    this.outcome = Objects.requireNonNull(outcome);
    this.stdout = stdout.clone();
    this.stderr = stderr.clone();
    this.warnings = List.copyOf(warnings);
    this.outputMetadata = Objects.requireNonNull(outputMetadata);
    this.stdoutTruncated = stdoutTruncated;
    this.stderrTruncated = stderrTruncated;
  }

  /**
   * {@return native terminal observation plus Java cause}
   */
  public WaitResult outcome() {
    return outcome;
  }

  /**
   * Exact retained stdout bytes. Returns a fresh defensive copy.
   *
   * @return a new copy of retained stdout bytes
   */
  public byte[] stdout() {
    return stdout.clone();
  }

  /**
   * Exact retained stderr bytes; empty for merged PTY output. Returns a fresh defensive copy.
   *
   * @return a new copy of retained stderr bytes, or an empty array for merged output
   */
  public byte[] stderr() {
    return stderr.clone();
  }

  /**
   * Exact copied native warning strings; no structured warning taxonomy is invented.
   *
   * @return exact copied native warning strings
   */
  public List<String> warnings() {
    return warnings;
  }

  /**
   * {@return typed optional native output metadata}
   */
  public Optional<ExecutionMetadata> outputMetadata() {
    return outputMetadata;
  }

  /**
   * True when the SDK knowingly omitted observed stdout bytes from the retained prefix. False does
   * not certify terminal transport completeness; the upstream PTY bridge does not report every
   * internal IO failure.
   *
   * @return {@code true} when the SDK knowingly omitted observed stdout bytes from the retained
   *     prefix
   */
  public boolean stdoutTruncated() {
    return stdoutTruncated;
  }

  /**
   * True when the SDK knowingly omitted observed stderr bytes from the retained prefix. The flag
   * does not claim detection of unreported native transport loss.
   *
   * @return {@code true} when the SDK knowingly omitted observed stderr bytes from the retained
   *     prefix
   */
  public boolean stderrTruncated() {
    return stderrTruncated;
  }

  /**
   * Decodes retained stdout bytes with malformed/unmappable input action REPORT; it never silently
   * replaces bytes.
   *
   * @param charset Explicit decoder charset.
   * @return the retained stdout decoded with the requested charset
   * @throws CharacterCodingException if retained bytes are malformed or unmappable for the selected
   *     charset
   * @throws NullPointerException if {@code charset} is {@code null}
   */
  public String stdoutText(Charset charset) throws CharacterCodingException {
    return decode(stdout, charset);
  }

  /**
   * Decodes retained stderr bytes with malformed/unmappable input action REPORT; it never silently
   * replaces bytes.
   *
   * @param charset Explicit decoder charset.
   * @return the retained stderr decoded with the requested charset
   * @throws CharacterCodingException if retained bytes are malformed or unmappable for the selected
   *     charset
   * @throws NullPointerException if {@code charset} is {@code null}
   */
  public String stderrText(Charset charset) throws CharacterCodingException {
    return decode(stderr, charset);
  }

  /**
   * Strictly decodes retained stdout as UTF-8 with REPORT behavior.
   *
   * @return the retained stdout decoded as UTF-8
   * @throws CharacterCodingException if retained bytes are malformed or unmappable for the selected
   *     charset
   */
  public String stdoutUtf8() throws CharacterCodingException {
    return stdoutText(StandardCharsets.UTF_8);
  }

  /**
   * Strictly decodes retained stderr as UTF-8 with REPORT behavior.
   *
   * @return the retained stderr decoded as UTF-8
   * @throws CharacterCodingException if retained bytes are malformed or unmappable for the selected
   *     charset
   */
  public String stderrUtf8() throws CharacterCodingException {
    return stderrText(StandardCharsets.UTF_8);
  }

  private final WaitResult outcome;
  private final byte[] stdout;
  private final byte[] stderr;
  private final List<String> warnings;
  private final Optional<ExecutionMetadata> outputMetadata;
  private final boolean stdoutTruncated;
  private final boolean stderrTruncated;

  /**
   * Decodes the supplied bytes without replacing malformed or unmappable input.
   *
   * @param bytes the bytes to decode
   * @param charset the requested character encoding
   * @return the decoded text
   * @throws CharacterCodingException if decoding fails
   */
  private static String decode(byte[] bytes, Charset charset) throws CharacterCodingException {
    return Objects.requireNonNull(charset)
        .newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes))
        .toString();
  }
}
