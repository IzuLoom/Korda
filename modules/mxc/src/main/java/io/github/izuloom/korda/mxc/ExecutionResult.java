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
 * failures cannot be detected or reconstructed through this ABI. Validation: Non-null and
 * immutable-value rules apply. Values own defensive immutable copies; byte-array inputs and outputs
 * are cloned. Collections preserve order, reject null members and are unmodifiable. No native
 * resource is retained. Immutable values may be freely shared across threads.
 */
public final class ExecutionResult {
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
   * Returns the structural hash corresponding to equals, using array content where applicable.
   * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
   * preserve order, reject null members and are unmodifiable. No native resource is retained.
   * Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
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
   * Returns a diagnostic type/shape summary without environment values, input/output bytes, JSON
   * contents or raw native messages. Values own defensive immutable copies; byte-array inputs and
   * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
   * native resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the value described above
   */
  public String toString() {
    return "ExecutionResult[redacted]";
  }

  /**
   * Constructs a detached immutable result, defensively copying all arrays and collections. Values
   * own defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve
   * order, reject null members and are unmodifiable. No native resource is retained. Immutable
   * values may be freely shared across threads.
   *
   * @param outcome Native terminal observation plus Java cause.
   * @param stdout Exact retained stdout bytes.
   * @param stderr Exact retained stderr bytes; empty for merged PTY output.
   * @param warnings Exact copied native warning strings; no structured warning taxonomy is
   *     invented.
   * @param outputMetadata Typed optional native output metadata.
   * @param stdoutTruncated True when the stdout retained prefix omitted bytes.
   * @param stderrTruncated True when the stderr retained prefix omitted bytes.
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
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
   * Native terminal observation plus Java cause. Values own defensive immutable copies; byte-array
   * inputs and outputs are cloned. Collections preserve order, reject null members and are
   * unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @return the observed result described above
   */
  public WaitResult outcome() {
    return outcome;
  }

  /**
   * Exact retained stdout bytes. Returns a fresh defensive copy. Values own defensive immutable
   * copies; byte-array inputs and outputs are cloned. Collections preserve order, reject null
   * members and are unmodifiable. No native resource is retained. Immutable values may be freely
   * shared across threads.
   *
   * @return the observed result described above
   */
  public byte[] stdout() {
    return stdout.clone();
  }

  /**
   * Exact retained stderr bytes; empty for merged PTY output. Returns a fresh defensive copy.
   * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
   * preserve order, reject null members and are unmodifiable. No native resource is retained.
   * Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public byte[] stderr() {
    return stderr.clone();
  }

  /**
   * Exact copied native warning strings; no structured warning taxonomy is invented. Values own
   * defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve
   * order, reject null members and are unmodifiable. No native resource is retained. Immutable
   * values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public List<String> warnings() {
    return warnings;
  }

  /**
   * Typed optional native output metadata. Values own defensive immutable copies; byte-array inputs
   * and outputs are cloned. Collections preserve order, reject null members and are unmodifiable.
   * No native resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public Optional<ExecutionMetadata> outputMetadata() {
    return outputMetadata;
  }

  /**
   * True when the SDK knowingly omitted observed stdout bytes from the retained prefix. False does
   * not certify terminal transport completeness; the upstream PTY bridge does not report every
   * internal IO failure. Values own defensive immutable copies; byte-array inputs and outputs are
   * cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the value described above
   */
  public boolean stdoutTruncated() {
    return stdoutTruncated;
  }

  /**
   * True when the SDK knowingly omitted observed stderr bytes from the retained prefix. The flag
   * does not claim detection of unreported native transport loss. Values own defensive immutable
   * copies; byte-array inputs and outputs are cloned. Collections preserve order, reject null
   * members and are unmodifiable. No native resource is retained. Immutable values may be freely
   * shared across threads.
   *
   * @return the value described above
   */
  public boolean stderrTruncated() {
    return stderrTruncated;
  }

  /**
   * Decodes retained stdout bytes with malformed/unmappable input action REPORT; it never silently
   * replaces bytes. Values own defensive immutable copies; byte-array inputs and outputs are
   * cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   *
   * @param charset Explicit decoder charset.
   * @return the value described above
   * @throws CharacterCodingException if retained bytes are malformed or unmappable for the selected
   *     charset
   * @throws NullPointerException if a non-null argument or collection element is null
   */
  public String stdoutText(Charset charset) throws CharacterCodingException {
    return decode(stdout, charset);
  }

  /**
   * Decodes retained stderr bytes with malformed/unmappable input action REPORT; it never silently
   * replaces bytes. Values own defensive immutable copies; byte-array inputs and outputs are
   * cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   *
   * @param charset Explicit decoder charset.
   * @return the value described above
   * @throws CharacterCodingException if retained bytes are malformed or unmappable for the selected
   *     charset
   * @throws NullPointerException if a non-null argument or collection element is null
   */
  public String stderrText(Charset charset) throws CharacterCodingException {
    return decode(stderr, charset);
  }

  /**
   * Strictly decodes retained stdout as UTF-8 with REPORT behavior. Values own defensive immutable
   * copies; byte-array inputs and outputs are cloned. Collections preserve order, reject null
   * members and are unmodifiable. No native resource is retained. Immutable values may be freely
   * shared across threads.
   *
   * @return the value described above
   * @throws CharacterCodingException if retained bytes are malformed or unmappable for the selected
   *     charset
   */
  public String stdoutUtf8() throws CharacterCodingException {
    return stdoutText(StandardCharsets.UTF_8);
  }

  /**
   * Strictly decodes retained stderr as UTF-8 with REPORT behavior. Values own defensive immutable
   * copies; byte-array inputs and outputs are cloned. Collections preserve order, reject null
   * members and are unmodifiable. No native resource is retained. Immutable values may be freely
   * shared across threads.
   *
   * @return the value described above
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

  private static String decode(byte[] bytes, Charset charset) throws CharacterCodingException {
    return Objects.requireNonNull(charset)
        .newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes))
        .toString();
  }
}
