package io.github.izuloom.korda.mxc;

import java.time.Duration;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeoutException;

/**
 * Explicit result, cancellation and resource-cleanup protocol. The operation owns completion and
 * cleanup state; cancelling a derived CompletableFuture only cancels that observer. cancel is the
 * only request to the operation protocol; await timeouts are observer timeouts. All operation
 * methods are thread-safe and linearize terminal publication exactly once. cleanup settles only
 * when native access and owned cleanup have actually ended.
 *
 * @param <T> immutable operation result type
 */
public interface MxcOperation<T> {
  /**
   * Observes this operation's result. A mutable future derived from the stage has independent
   * completion and cancellation state.
   *
   * @return a read-only stage observing the operation result
   */
  public CompletionStage<T> completion();

  /**
   * Requests contract-specific cancellation. Owned run/capture requests termination; wait
   * observations only detach. Queued resize is removed without execution; a dispatched resize only
   * cancels observation and never kills the process. The result is not proof of native quiescence.
   *
   * @return the disposition of this cancellation request
   */
  public CancellationDisposition cancel();

  /**
   * Waits for result publication. Interruption affects this observer only and throws
   * InterruptedException; it does not implicitly request native termination. Operation cancellation
   * throws CancellationException; an SDK failure is rethrown as its typed MxcException rather than
   * wrapped in ExecutionException.
   *
   * @return the published operation result
   * @throws InterruptedException if the calling thread is interrupted while waiting
   * @throws java.util.concurrent.CancellationException if the operation is cancelled
   * @throws MxcException if the operation completes with an SDK failure
   */
  public T await() throws InterruptedException;

  /**
   * Waits up to the monotonic observer budget. TimeoutException does not modify execution deadline
   * or cancel native work. Operation cancellation throws CancellationException and an SDK failure
   * is rethrown as its typed MxcException.
   *
   * @param timeout Nonnegative observer budget fitting signed nanoseconds; zero performs a
   *     nonblocking terminal check.
   * @return the published operation result
   * @throws InterruptedException if the calling thread is interrupted while waiting
   * @throws TimeoutException if only the observer deadline expires
   * @throws NullPointerException if {@code timeout} is {@code null}
   * @throws IllegalArgumentException if the timeout is negative or exceeds the signed nanosecond
   *     range
   * @throws java.util.concurrent.CancellationException if the operation is cancelled
   * @throws MxcException if the operation completes with an SDK failure
   */
  public T await(Duration timeout) throws InterruptedException, TimeoutException;

  /**
   * Observes the end of native work and the release of resources owned by this operation. Result
   * publication can occur before this stage completes.
   *
   * @return a read-only stage observing actual cleanup
   */
  public CompletionStage<CleanupReport> cleanup();
}
