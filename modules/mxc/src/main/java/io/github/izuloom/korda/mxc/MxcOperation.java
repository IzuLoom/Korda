package io.github.izuloom.korda.mxc;

import java.time.Duration;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeoutException;

/**
 * Explicit result, cancellation and resource-cleanup protocol. Validation: Non-null and
 * immutable-value rules apply. The operation owns completion and cleanup state; cancelling a
 * derived CompletableFuture only cancels that observer. cancel is the only request to the operation
 * protocol; await timeouts are observer timeouts. All operation methods are thread-safe and
 * linearize terminal publication exactly once. cleanup settles only when native access and owned
 * cleanup have actually ended.
 *
 * @param <T> immutable operation result type
 */
public interface MxcOperation<T> {
  /**
   * Returns a read-only observation stage. toCompletableFuture returns a detached observation;
   * cancelling/completing it cannot mutate this operation. The operation owns completion and
   * cleanup state; cancelling a derived CompletableFuture only cancels that observer. cancel is the
   * only request to the operation protocol; await timeouts are observer timeouts. All operation
   * methods are thread-safe and linearize terminal publication exactly once. cleanup settles only
   * when native access and owned cleanup have actually ended.
   *
   * @return the observed result described above
   */
  public CompletionStage<T> completion();

  /**
   * Requests contract-specific cancellation. Owned run/capture requests termination; wait
   * observations only detach. Queued resize is removed without execution; a dispatched resize only
   * cancels observation and never kills the process. The result is not proof of native quiescence.
   * The operation owns completion and cleanup state; cancelling a derived CompletableFuture only
   * cancels that observer. cancel is the only request to the operation protocol; await timeouts are
   * observer timeouts. All operation methods are thread-safe and linearize terminal publication
   * exactly once. cleanup settles only when native access and owned cleanup have actually ended.
   *
   * @return the observed result described above
   */
  public CancellationDisposition cancel();

  /**
   * Waits for result publication. Interruption affects this observer only and throws
   * InterruptedException; it does not implicitly request native termination. Operation cancellation
   * throws CancellationException; an SDK failure is rethrown as its typed MxcException rather than
   * wrapped in ExecutionException. The operation owns completion and cleanup state; cancelling a
   * derived CompletableFuture only cancels that observer. cancel is the only request to the
   * operation protocol; await timeouts are observer timeouts. All operation methods are thread-safe
   * and linearize terminal publication exactly once. cleanup settles only when native access and
   * owned cleanup have actually ended.
   *
   * @return the observed result described above
   * @throws InterruptedException if this waiting observer is interrupted; the operation-specific
   *     cancellation rule still applies
   */
  public T await() throws InterruptedException;

  /**
   * Waits up to the monotonic observer budget. TimeoutException does not modify execution deadline
   * or cancel native work. Operation cancellation throws CancellationException and an SDK failure
   * is rethrown as its typed MxcException. The operation owns completion and cleanup state;
   * cancelling a derived CompletableFuture only cancels that observer. cancel is the only request
   * to the operation protocol; await timeouts are observer timeouts. All operation methods are
   * thread-safe and linearize terminal publication exactly once. cleanup settles only when native
   * access and owned cleanup have actually ended.
   *
   * @param timeout Nonnegative observer budget fitting signed nanoseconds; zero performs a
   *     nonblocking terminal check.
   * @return the observed result described above
   * @throws InterruptedException if this waiting observer is interrupted; the operation-specific
   *     cancellation rule still applies
   * @throws TimeoutException if only the observer deadline expires
   * @throws NullPointerException if a non-null argument or collection element is null
   */
  public T await(Duration timeout) throws InterruptedException, TimeoutException;

  /**
   * Returns independent read-only actual-cleanup completion. Result completion and resource
   * quiescence are distinct; cleanup never reports success before native safety obligations end.
   * The operation owns completion and cleanup state; cancelling a derived CompletableFuture only
   * cancels that observer. cancel is the only request to the operation protocol; await timeouts are
   * observer timeouts. All operation methods are thread-safe and linearize terminal publication
   * exactly once. cleanup settles only when native access and owned cleanup have actually ended.
   *
   * @return the observed result described above
   */
  public CompletionStage<CleanupReport> cleanup();
}
