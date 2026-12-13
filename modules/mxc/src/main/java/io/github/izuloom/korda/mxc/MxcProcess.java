package io.github.izuloom.korda.mxc;

import java.io.InputStream;
import java.io.OutputStream;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeoutException;

/**
 * A caller-owned process with bounded streams and serialized native process control. Closing the
 * process closes its borrowed stream wrappers.
 *
 * <p>A stream accessor claims that endpoint for direct use. Capture needs all available endpoints
 * to remain unclaimed. Concurrent calls on one wrapper share a single byte sequence. Different
 * streams can progress independently.
 */
public interface MxcProcess extends AutoCloseable {
  /**
   * Reads the cached native process identifier. The identifier may refer to the backend's launcher
   * process.
   *
   * @return the unsigned 32-bit process identifier as a {@code long}
   */
  public long pid();

  /**
   * Reads only the cached authoritative terminal result, published after serialized native wait
   * finalization. Before then returns Optional.empty even if try_wait has observed an exit. PTY
   * finalization first waits for natural bridge-output EOF or an explicitly recorded
   * drain/forced-close outcome, so publication can follow the configured post-terminal drain
   * interval. It claims/discards no endpoint, registers no observer and performs no native call;
   * terminal observation does not imply physical IO cleanup.
   *
   * @return the published terminal result, or an empty optional while finalization is pending
   */
  public Optional<WaitResult> poll();

  /**
   * Obtains the same borrowed stdin wrapper and claims this endpoint for manual use. Absent for
   * inherited stdio. Writes use the bounded queue; flush acknowledges delivery to the owned OS
   * pipe, not terminal processing or workload receipt. Closing flushes accepted bytes within
   * closeTimeout and closes that pipe, reporting incomplete delivery as IOException. For PTY this
   * requests the upstream bridge canonical-mode VEOF behavior; raw-mode applications require their
   * own completion protocol and are not promised terminal EOF. The returned wrapper serializes
   * concurrent calls. Queue write/flush interruption throws InterruptedIOException with
   * bytesTransferred where applicable and restores interrupt status. Endpoint close alone does not
   * request process termination.
   *
   * @return the borrowed stdin stream, if the process has a Java-managed input endpoint
   * @throws IllegalStateException if the stdin endpoint is closing or already assigned to another
   *     consumer
   */
  public Optional<OutputStream> stdin();

  /**
   * Obtains the same borrowed stdout wrapper and claims manual consumption. Absent for inherited
   * stdio. User code must drain claimed output concurrently with a wait. PTY output arrives through
   * an ordinary upstream bridge pipe; an EIO on the transferred pipe is IO_ERROR (IOException for
   * direct reads), never successful EOF. The returned wrapper serializes concurrent calls. Queue
   * read interruption throws InterruptedIOException and restores interrupt status. Stream close
   * discards its buffered remainder, observes owner-side closure within client closeTimeout and
   * reports overdue closure as IOException; it does not request process termination.
   *
   * @return the borrowed stdout stream, if the process has a Java-managed output endpoint
   * @throws IllegalStateException if the stdout endpoint is closing or already assigned to another
   *     consumer
   */
  public Optional<InputStream> stdout();

  /**
   * Obtains the same borrowed stderr wrapper and claims manual consumption. Absent for inherited
   * stdio and for merged PTY output. The returned wrapper serializes concurrent calls. Queue read
   * interruption throws InterruptedIOException and restores interrupt status. Stream close discards
   * its buffered remainder, observes owner-side closure within client closeTimeout and reports
   * overdue closure as IOException; it does not request process termination.
   *
   * @return the borrowed stderr stream, if the process has a separate Java-managed error endpoint
   * @throws IllegalStateException if the stderr endpoint is closing or already assigned to another
   *     consumer
   */
  public Optional<InputStream> stderr();

  /**
   * Observes the authoritative terminal result after serialized native wait finalization. The first
   * wait switches unclaimed outputs to discard and closes unclaimed stdin; claimed outputs remain
   * the caller's responsibility. For PTY, normal finalization waits for natural bridge-output EOF,
   * or records drain timeout/explicit forced closure before calling native wait; this avoids the
   * native finalizer's one-second bridge cutoff. Native exit alone can therefore precede completion
   * of this observation. Interruption affects observation only.
   *
   * @return the published terminal result
   * @throws InterruptedException if the calling thread is interrupted while waiting
   * @throws MxcException if native process finalization fails
   */
  public WaitResult waitFor() throws InterruptedException;

  /**
   * Same ownership and PTY finalization ordering as waitFor(); throws TimeoutException on observer
   * deadline without killing the process or setting its native timeout bit. A timeout may occur
   * after native exit while output draining or native finalization remains pending.
   *
   * @param timeout Nonnegative monotonic observer budget; zero only checks current completion.
   * @return the published terminal result
   * @throws InterruptedException if the calling thread is interrupted while waiting
   * @throws TimeoutException if only the observer deadline expires
   * @throws NullPointerException if {@code timeout} is {@code null}
   * @throws MxcException if native process finalization fails
   * @throws IllegalArgumentException if the timeout is negative or exceeds the signed nanosecond
   *     range
   */
  public WaitResult waitFor(Duration timeout) throws InterruptedException, TimeoutException;

  /**
   * Creates a cancellation-independent wait observer, applying the same unclaimed-stdio transition
   * and PTY drain-before-finalization ordering as waitFor. Cancelling it never terminates the
   * shared process and removes its registry entry in O(1). At most 1024 live wait registrations are
   * permitted per process; additional registrations fail RESOURCE_LIMIT.
   *
   * @return an independent wait operation that observes the terminal result
   * @throws MxcException if the maximum number of live wait observers is reached
   */
  public MxcOperation<WaitResult> waitForAsync();

  /**
   * Idempotently requests native tree termination under the control owner and observes the eventual
   * authoritative terminal result, including PTY drain-before-finalization ordering. As a public
   * terminal observation it applies the same first-wait transition: discard unclaimed outputs and
   * close unclaimed stdin; directly claimed and capture-owned endpoints retain their owners.
   * Internal cancellation/termination flags do not apply this public transition or steal capture
   * ownership. The stage is read-only and termination still owes reaping and stream cleanup.
   *
   * @return the read-only stage that publishes the terminal result
   */
  public CompletionStage<WaitResult> terminate();

  /**
   * Atomically claims all available untouched endpoints; rejects any previous direct stream claim,
   * wait/discard transition, concurrent capture or inherited stdio with IllegalStateException.
   * Feeds bounded input then closes its pipe, drains outputs concurrently, and cancellation owns
   * termination. PTY input closure requests canonical-mode VEOF but does not end a raw-mode
   * application. On native terminal observation, start the configured drain deadline and obtain
   * natural bridge-output EOF before native wait; an expired deadline is DRAIN_TIMEOUT with
   * available partial output, never successful capture. Upstream bridge errors that become EOF
   * without ABI diagnostics cannot be inferred or assigned a synthetic truncation flag.
   *
   * @param options Bounded retained output, stdin payload and drain policy.
   * @return the operation that publishes the captured output and terminal result
   * @throws NullPointerException if {@code options} is {@code null}
   * @throws IllegalStateException if the process uses inherited streams, a stream is already
   *     claimed or cleanup has begun
   */
  public MxcOperation<ExecutionResult> capture(CaptureOptions options);

  /**
   * Returns the latest immutable cached native warning snapshot; it does not race a Rust handle
   * getter. The final snapshot is refreshed after serialized native wait finalization and before
   * terminal-result publication; PTY bridge failures that upstream does not report are not invented
   * as warnings.
   *
   * @return the latest immutable cached native warning snapshot
   */
  public List<String> warnings();

  /**
   * Returns the latest detached metadata snapshot; the final snapshot is refreshed after serialized
   * native wait finalization and before terminal-result publication.
   *
   * @return the latest detached metadata snapshot
   */
  public Optional<ExecutionMetadata> outputMetadata();

  /**
   * Idempotently rejects new operations, requests termination if needed, wakes endpoint users and
   * starts safe cleanup. Explicit close may force endpoint closure and discard unread data; it
   * never turns incomplete capture into a successful result. Returns the same semantic read-only
   * cleanup result; no premature free occurs, including while native PTY bridge threads are being
   * joined.
   *
   * @return the read-only stage that completes with the actual cleanup report
   */
  public CompletionStage<CleanupReport> closeAsync();

  /**
   * Initiates closeAsync and observes cleanup up to the owning client closeTimeout. Throws
   * MxcCleanupException with CLEANUP_TIMEOUT on budget exhaustion; interruption restores the thread
   * interrupt flag and throws that exception with CANCELLED and InterruptedException cause;
   * completed cleanup failures use the first failure code. The exception preserves actual cleanup,
   * which may remain pending. Idempotent and safe under concurrent calls.
   *
   * @throws MxcCleanupException if cleanup exceeds the budget, reports failure or the caller is
   *     interrupted
   */
  public void close();
}
