package io.github.izuloom.korda.mxc;

import io.github.izuloom.korda.mxc.internal.json.Values;
import java.util.Objects;
import java.util.Optional;

/**
 * Borrowed synchronous native telemetry facade with exact Linux not-applicable semantics. Calls
 * execute on the calling thread with private confined native-call storage; they do not create a
 * process owner or an asynchronous IO thread. Telemetry is a borrowed client view; closing the
 * client invalidates native calls. Returned values have no native lifetime. The view is
 * thread-safe. Each native call acquires a counted open-client query lease atomically with the
 * close gate, executes synchronously on the calling thread using confined temporary storage, and
 * releases its lease only after all native values and storage are freed. Close waits for existing
 * leases; new calls after close fail CLOSED. The leases do not consume process/lifecycle admission
 * slots. A valid internal trampoline exists for native consent actions; no Throwable crosses the
 * upcall boundary and Linux invokes no user presenter.
 */
public final class Telemetry {
  /**
   * Returns native effective consent; Linux returns NOT_APPLICABLE.
   *
   * @return native effective consent
   * @throws MxcException if the client is closed or the native telemetry call fails
   */
  public ConsentState consent() {
    return access.consent();
  }

  /**
   * Returns copied stored/effective consent and exact reason; Linux remains NOT_APPLICABLE.
   *
   * @return copied stored/effective consent and exact reason
   * @throws MxcException if the client is closed or the native telemetry call fails
   */
  public ConsentStatus consentStatus() {
    return access.consentStatus();
  }

  /**
   * Returns native prompt-needed state; false on Linux.
   *
   * @return {@code true} when the native runtime reports that a consent prompt is needed
   * @throws MxcException if the client is closed or the native telemetry call fails
   */
  public boolean needsConsentPrompt() {
    return access.needsConsentPrompt();
  }

  /**
   * Returns native administrative policy; Linux returns NOT_APPLICABLE.
   *
   * @return native administrative policy
   * @throws MxcException if the client is closed or the native telemetry call fails
   */
  public TelemetryPolicy policy() {
    return access.policy();
  }

  /**
   * Runs native withdrawal and returns its complete NOT_APPLICABLE Linux result.
   *
   * @return the outcome and resulting status returned by the native action
   * @throws MxcException if the client is closed or the native telemetry call fails
   */
  public ConsentActionOutcome withdrawConsent() {
    return access.withdrawConsent();
  }

  /**
   * Returns true exactly when policy() is BLOCKED. This is the Rust convenience predicate, not a
   * seventh C ABI telemetry export.
   *
   * @return {@code true} exactly when policy() is BLOCKED
   * @throws MxcException if the client is closed or the native telemetry call fails
   */
  public boolean isBlockedByPolicy() {
    return policy() == TelemetryPolicy.BLOCKED;
  }

  /**
   * Calls the native action using the valid internal non-null trampoline and no host presenter.
   * Linux returns NOT_APPLICABLE with zero presenter invocations.
   *
   * @return the outcome and resulting status returned by the native action
   * @throws MxcException if the client is closed or the native telemetry call fails
   */
  public ConsentActionOutcome requestConsent() {
    return access.requestConsent(Optional.empty(), Optional.empty());
  }

  /**
   * Calls the native consent action with unspecified locale. The valid internal trampoline exists
   * even though Linux performs no user callback.
   *
   * @param presenter Non-null host presenter, never invoked on this Linux baseline.
   * @return the outcome and resulting status returned by the native action
   * @throws NullPointerException if {@code presenter} is {@code null}
   * @throws MxcException if the client is closed or the native telemetry call fails
   */
  public ConsentActionOutcome requestConsent(ConsentPresenter presenter) {
    return requestConsent(presenter, Optional.empty());
  }

  /**
   * Calls the native action with the exact optional locale; Linux returns NOT_APPLICABLE and
   * invokes the presenter zero times.
   *
   * @param presenter Non-null host presenter, never invoked on Linux.
   * @param locale Optional well-formed locale text without embedded NUL.
   * @return the outcome and resulting status returned by the native action
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   * @throws MxcException if the client is closed or the native telemetry call fails
   * @throws IllegalArgumentException if the locale text is malformed Unicode, contains NUL or
   *     exceeds the UTF-8 budget
   */
  public ConsentActionOutcome requestConsent(ConsentPresenter presenter, Optional<String> locale) {
    Objects.requireNonNull(locale).ifPresent(value -> Values.text(value, false, false));
    return access.requestConsent(Optional.of(Objects.requireNonNull(presenter)), locale);
  }

  private final io.github.izuloom.korda.mxc.internal.spi.TelemetryAccess access;

  /**
   * Creates a borrowed view backed by the owning client.
   *
   * @param access the client's telemetry access
   */
  Telemetry(io.github.izuloom.korda.mxc.internal.spi.TelemetryAccess access) {
    this.access = Objects.requireNonNull(access);
  }
}
