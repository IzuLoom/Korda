package io.github.izuloom.korda.mxc;

import java.util.Objects;
import java.util.Optional;

/**
 * Unchecked SDK failure with a stable code, optional copied native detail and optional partial
 * result; ordinary nonzero process exit is never translated to this type. Validation: Non-null and
 * immutable-value rules apply. Native diagnostic text is copied before release. Exception values
 * never retain pointers, arenas or borrowed native strings. A cleanup exception may retain an
 * observer-only cleanup stage. Stored SDK fields are immutable; inherited Throwable mutation
 * methods retain their JDK contracts.
 */
@SuppressWarnings("serial")
public class MxcException extends RuntimeException {
  /**
   * Constructs a detached SDK exception; raw native messages are not interpolated into the default
   * message. Native diagnostic text is copied before release. Exception values never retain
   * pointers, arenas or borrowed native strings. A cleanup exception may retain an observer-only
   * cleanup stage. Stored SDK fields are immutable; inherited Throwable mutation methods retain
   * their JDK contracts.
   *
   * @param code Stable failure category.
   * @param message Sanitized SDK message.
   * @param nativeDetail Detached native details.
   * @param partialResult Detached partial capture, if any.
   * @param cause Optional causal exception.
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public MxcException(
      ErrorCode code,
      String message,
      Optional<NativeErrorDetail> nativeDetail,
      Optional<ExecutionResult> partialResult,
      Optional<Throwable> cause) {
    super(Objects.requireNonNull(message), Objects.requireNonNull(cause).orElse(null));
    this.code = Objects.requireNonNull(code);
    this.nativeDetail = Objects.requireNonNull(nativeDetail);
    this.partialResult = Objects.requireNonNull(partialResult);
  }

  /**
   * Returns the stable SDK category. Native diagnostic text is copied before release. Exception
   * values never retain pointers, arenas or borrowed native strings. A cleanup exception may retain
   * an observer-only cleanup stage. Stored SDK fields are immutable; inherited Throwable mutation
   * methods retain their JDK contracts.
   *
   * @return the observed result described above
   */
  public ErrorCode code() {
    return code;
  }

  /**
   * Returns explicitly inspectable copied C ABI detail. Native diagnostic text is copied before
   * release. Exception values never retain pointers, arenas or borrowed native strings. A cleanup
   * exception may retain an observer-only cleanup stage. Stored SDK fields are immutable; inherited
   * Throwable mutation methods retain their JDK contracts.
   *
   * @return the observed result described above
   */
  public Optional<NativeErrorDetail> nativeDetail() {
    return nativeDetail;
  }

  /**
   * Returns retained partial capture when failure occurred after output began. Native diagnostic
   * text is copied before release. Exception values never retain pointers, arenas or borrowed
   * native strings. A cleanup exception may retain an observer-only cleanup stage. Stored SDK
   * fields are immutable; inherited Throwable mutation methods retain their JDK contracts.
   *
   * @return the observed result described above
   */
  public Optional<ExecutionResult> partialResult() {
    return partialResult;
  }

  private static final long serialVersionUID = 1L;
  /**
   * Stable typed failure category.
   * @serial Stable typed failure category.
   */
  private final ErrorCode code;
  /**
   * Detached native diagnostics; no native resource is retained.
   * @serial Detached native diagnostics.
   */
  private final Optional<NativeErrorDetail> nativeDetail;
  /**
   * Immutable partial capture retained after a failed operation.
   * @serial Immutable retained partial capture.
   */
  private final Optional<ExecutionResult> partialResult;
}
