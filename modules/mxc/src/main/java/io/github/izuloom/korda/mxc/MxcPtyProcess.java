package io.github.izuloom.korda.mxc;

/**
 * Explicit PTY process. stdout is merged terminal output and stderr is always Optional.empty. The
 * pinned engine transfers ordinary pipes serviced by two native bridge threads, not the terminal
 * master. Native terminal-master EIO handling belongs to Rust; EIO on a transferred pipe remains an
 * IO failure. Normal finalization drains bridge output to natural EOF or records the configured
 * drain failure before native wait/free can stop the bridge. Closing input requests canonical VEOF;
 * raw-mode completion remains application-defined. Upstream bridge reader/sink failures may close
 * the pipe without ABI diagnostics, so a complete-looking stream cannot certify every terminal byte
 * was delivered. Validation: Non-null and immutable-value rules apply. The caller owns the returned
 * process. Its stdio wrappers are borrowed children closed by process close. A stream accessor
 * claims the direction for manual consumption; capture atomically claims untouched stdio and
 * refuses competing access. Process control is thread-safe and serialized privately. Each returned
 * InputStream/OutputStream serializes concurrent calls on the same wrapper; separate directions
 * progress independently. Multiple readers share one logical byte sequence, not cloned independent
 * streams. No direct concurrent Rust handle access is permitted.
 */
public interface MxcPtyProcess extends MxcProcess {
  /**
   * Waits for serialized native resize completion without a hidden hard deadline. Interruption
   * applies resize cancellation: remove a queued command in O(1), or detach observation after
   * dispatch without killing the process. Cached size updates only after actual native success.
   * Closing rejects queued commands with CLOSED. The caller owns the returned process. Its stdio
   * wrappers are borrowed children closed by process close. A stream accessor claims the direction
   * for manual consumption; capture atomically claims untouched stdio and refuses competing access.
   * Process control is thread-safe and serialized privately. Each returned InputStream/OutputStream
   * serializes concurrent calls on the same wrapper; separate directions progress independently.
   * Multiple readers share one logical byte sequence, not cloned independent streams. No direct
   * concurrent Rust handle access is permitted.
   *
   * @param size Validated columns/rows in 1..32767; the native carrier is u16.
   * @throws InterruptedException if this waiting observer is interrupted; the operation-specific
   *     cancellation rule still applies
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws MxcException if the native/runtime/capability contract fails; workload nonzero exit
   *     alone is not such a failure
   */
  public void resize(PtySize size) throws InterruptedException;

  /**
   * Queues within the fixed 64-entry resize capacity or fails RESOURCE_LIMIT, and returns an
   * operation yielding the applied size after native success. Cancelling an undispatched command
   * removes it in O(1) without native execution; after dispatch it cancels observation only, leaves
   * the process running and keeps cleanup pending until the call ends. Cached size follows the
   * actual native result even after observation cancellation. Use await(Duration) for an observer
   * budget; closing rejects queued commands with CLOSED. The caller owns the returned process. Its
   * stdio wrappers are borrowed children closed by process close. A stream accessor claims the
   * direction for manual consumption; capture atomically claims untouched stdio and refuses
   * competing access. Process control is thread-safe and serialized privately. Each returned
   * InputStream/OutputStream serializes concurrent calls on the same wrapper; separate directions
   * progress independently. Multiple readers share one logical byte sequence, not cloned
   * independent streams. No direct concurrent Rust handle access is permitted.
   *
   * @param size Validated columns/rows in 1..32767; the native carrier is u16.
   * @return the observed result described above
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws MxcException if the native/runtime/capability contract fails; workload nonzero exit
   *     alone is not such a failure
   */
  public MxcOperation<PtySize> resizeAsync(PtySize size);

  /**
   * Returns the last successful cached size, starting with the explicit spawn size; this does not
   * query the terminal concurrently. The caller owns the returned process. Its stdio wrappers are
   * borrowed children closed by process close. A stream accessor claims the direction for manual
   * consumption; capture atomically claims untouched stdio and refuses competing access. Process
   * control is thread-safe and serialized privately. Each returned InputStream/OutputStream
   * serializes concurrent calls on the same wrapper; separate directions progress independently.
   * Multiple readers share one logical byte sequence, not cloned independent streams. No direct
   * concurrent Rust handle access is permitted.
   *
   * @return the observed result described above
   */
  public PtySize size();
}
