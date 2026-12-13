package io.github.izuloom.korda.mxc;

/**
 * Explicit PTY process. stdout is merged terminal output and stderr is always Optional.empty. The
 * pinned engine transfers ordinary pipes serviced by two native bridge threads, not the terminal
 * master. Native terminal-master EIO handling belongs to Rust; EIO on a transferred pipe remains an
 * IO failure. Normal finalization drains bridge output to natural EOF or records the configured
 * drain failure before native wait/free can stop the bridge. Closing input requests canonical VEOF;
 * raw-mode completion remains application-defined. Upstream bridge reader/sink failures may close
 * the pipe without ABI diagnostics, so a complete-looking stream cannot certify every terminal byte
 * was delivered.
 */
public interface MxcPtyProcess extends MxcProcess {
  /**
   * Waits for serialized native resize completion without a hidden hard deadline. Interruption
   * applies resize cancellation: remove a queued command in O(1), or detach observation after
   * dispatch without killing the process. Cached size updates only after actual native success.
   * Closing rejects queued commands with CLOSED.
   *
   * @param size Validated columns/rows in 1..32767; the native carrier is u16.
   * @throws InterruptedException if the calling thread is interrupted while waiting
   * @throws NullPointerException if {@code size} is {@code null}
   * @throws MxcException if the process cannot accept the resize or the native resize fails
   */
  public void resize(PtySize size) throws InterruptedException;

  /**
   * Queues within the fixed 64-entry resize capacity or fails RESOURCE_LIMIT, and returns an
   * operation yielding the applied size after native success. Cancelling an undispatched command
   * removes it in O(1) without native execution; after dispatch it cancels observation only, leaves
   * the process running and keeps cleanup pending until the call ends. Cached size follows the
   * actual native result even after observation cancellation. Use await(Duration) for an observer
   * budget; closing rejects queued commands with CLOSED.
   *
   * @param size Validated columns/rows in 1..32767; the native carrier is u16.
   * @return the operation that publishes the applied terminal size
   * @throws NullPointerException if {@code size} is {@code null}
   * @throws MxcException if the process cannot accept the resize or the queue is full
   */
  public MxcOperation<PtySize> resizeAsync(PtySize size);

  /**
   * Reads the terminal dimensions last acknowledged by the local process owner without querying the
   * native terminal.
   *
   * @return the last successfully applied size, initially the requested spawn size
   */
  public PtySize size();
}
