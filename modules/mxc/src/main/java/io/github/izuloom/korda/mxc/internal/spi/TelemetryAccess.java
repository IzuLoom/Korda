package io.github.izuloom.korda.mxc.internal.spi;

import io.github.izuloom.korda.mxc.ConsentActionOutcome;
import io.github.izuloom.korda.mxc.ConsentPresenter;
import io.github.izuloom.korda.mxc.ConsentState;
import io.github.izuloom.korda.mxc.ConsentStatus;
import io.github.izuloom.korda.mxc.TelemetryPolicy;
import java.util.Optional;

/** Synchronous native queries; implementations hold a client query lease. */
public interface TelemetryAccess {
  /** Reads the native telemetry consent value. */
  ConsentState consent();

  /** Reads the native telemetry consent state and availability. */
  ConsentStatus consentStatus();

  /** Checks whether the native runtime requests a telemetry consent prompt. */
  boolean needsConsentPrompt();

  /** Reads the current telemetry policy from the runtime. */
  TelemetryPolicy policy();

  /** Requests withdrawal of telemetry consent. */
  ConsentActionOutcome withdrawConsent();

  /** Invokes the supplied presenter for the requested locale and reports the native consent outcome. */
  ConsentActionOutcome requestConsent(
      Optional<ConsentPresenter> presenter, Optional<String> locale);
}
