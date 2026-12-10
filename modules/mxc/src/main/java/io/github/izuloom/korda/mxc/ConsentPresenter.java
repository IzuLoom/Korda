package io.github.izuloom.korda.mxc;

/**
 * Host presenter abstraction retained for cross-language API coverage. The Linux engine never
 * invokes it. Validation: Non-null and immutable-value rules apply. Telemetry is a borrowed client
 * view; closing the client invalidates native calls. Returned values have no native lifetime. The
 * view is thread-safe. Each native call acquires a counted open-client query lease atomically with
 * the close gate, executes synchronously on the calling thread using confined temporary storage,
 * and releases its lease only after all native values and storage are freed. Close waits for
 * existing leases; new calls after close fail CLOSED. The leases do not consume process/lifecycle
 * admission slots. A valid internal trampoline exists for native consent actions; no Throwable
 * crosses the upcall boundary and Linux invokes no user presenter.
 */
public interface ConsentPresenter {
  /**
   * Returns a non-null explicit decision or throws Exception. The private trampoline catches every
   * Throwable and converts failures to the native presenter-error sentinel; no exception crosses
   * FFM. Telemetry is a borrowed client view; closing the client invalidates native calls. Returned
   * values have no native lifetime. The view is thread-safe. Each native call acquires a counted
   * open-client query lease atomically with the close gate, executes synchronously on the calling
   * thread using confined temporary storage, and releases its lease only after all native values
   * and storage are freed. Close waits for existing leases; new calls after close fail CLOSED. The
   * leases do not consume process/lifecycle admission slots. A valid internal trampoline exists for
   * native consent actions; no Throwable crosses the upcall boundary and Linux invokes no user
   * presenter.
   *
   * @param prompt Detached canonical prompt for the duration of a host presentation.
   * @return the observed result described above
   * @throws Exception if the host presenter cannot provide a decision
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws MxcException if the native/runtime/capability contract fails; workload nonzero exit
   *     alone is not such a failure
   */
  public ConsentDecision present(ConsentPrompt prompt) throws Exception;
}
