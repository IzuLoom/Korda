package io.github.izuloom.korda.mxc;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Synchronous cleanup timeout/failure with continued access to actual asynchronous cleanup
 * completion. Validation: Non-null and immutable-value rules apply. Native diagnostic text is
 * copied before release. Exception values never retain pointers, arenas or borrowed native strings.
 * A cleanup exception may retain an observer-only cleanup stage. Stored SDK fields are immutable;
 * inherited Throwable mutation methods retain their JDK contracts.
 */
@SuppressWarnings("serial")
public final class MxcCleanupException extends MxcException {
  /**
   * Constructs a CLEANUP_TIMEOUT exception without freeing still-live resources. Native diagnostic
   * text is copied before release. Exception values never retain pointers, arenas or borrowed
   * native strings. A cleanup exception may retain an observer-only cleanup stage. Stored SDK
   * fields are immutable; inherited Throwable mutation methods retain their JDK contracts.
   *
   * @param message Sanitized cleanup explanation.
   * @param cleanup Observer-only cleanup stage which remains live after this exception.
   * @param nativeDetail Detached native detail if present.
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public MxcCleanupException(
      String message,
      CompletionStage<CleanupReport> cleanup,
      Optional<NativeErrorDetail> nativeDetail) {
    this(ErrorCode.CLEANUP_TIMEOUT, message, cleanup, nativeDetail, Optional.empty());
  }

  /**
   * Constructs a typed cleanup-observation failure without changing native resource lifetime. The
   * supplied cleanup stage remains observable independently. Native diagnostic text is copied
   * before release. Exception values never retain pointers, arenas or borrowed native strings. A
   * cleanup exception may retain an observer-only cleanup stage. Stored SDK fields are immutable;
   * inherited Throwable mutation methods retain their JDK contracts.
   *
   * @param code CANCELLED for an interrupted close observer, CLEANUP_TIMEOUT for budget expiry, or
   *     the first completed cleanup failure category.
   * @param message Sanitized cleanup explanation.
   * @param cleanup Observer-only actual cleanup stage, which may still be pending.
   * @param nativeDetail Detached native detail if present.
   * @param cause Optional cause, including InterruptedException after restoring the current thread
   *     interrupt flag.
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public MxcCleanupException(
      ErrorCode code,
      String message,
      CompletionStage<CleanupReport> cleanup,
      Optional<NativeErrorDetail> nativeDetail,
      Optional<Throwable> cause) {
    super(code, message, nativeDetail, Optional.empty(), cause);
    CompletableFuture<CleanupReport> observer = new CompletableFuture<>();
    Objects.requireNonNull(cleanup)
        .whenComplete((result, failure) -> {
          if (failure == null) observer.complete(result);
          else observer.completeExceptionally(failure);
        });
    this.cleanup = observer.minimalCompletionStage();
  }

  /**
   * Returns the observer-only stage for the same actual cleanup; cancelling a derived future never
   * cancels cleanup. Native diagnostic text is copied before release. Exception values never retain
   * pointers, arenas or borrowed native strings. A cleanup exception may retain an observer-only
   * cleanup stage. Stored SDK fields are immutable; inherited Throwable mutation methods retain
   * their JDK contracts.
   *
   * @return the observed result described above
   */
  public CompletionStage<CleanupReport> cleanup() {
    return cleanup;
  }

  private static final long serialVersionUID = 1L;
  /**
   * Observer-only completion of actual cleanup; never a native owner.
   * @serial Observer-only completion of actual cleanup.
   */
  private final CompletionStage<CleanupReport> cleanup;
}
