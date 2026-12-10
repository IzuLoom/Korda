package io.github.izuloom.korda.mxc.internal.spi;

import io.github.izuloom.korda.mxc.ConsentActionOutcome;
import io.github.izuloom.korda.mxc.ConsentPresenter;
import io.github.izuloom.korda.mxc.ConsentState;
import io.github.izuloom.korda.mxc.ConsentStatus;
import io.github.izuloom.korda.mxc.TelemetryPolicy;
import java.util.Optional;

/** Synchronous native queries; implementations hold a client query lease. */
public interface TelemetryAccess {
  ConsentState consent();

  ConsentStatus consentStatus();

  boolean needsConsentPrompt();

  TelemetryPolicy policy();

  ConsentActionOutcome withdrawConsent();

  ConsentActionOutcome requestConsent(
      Optional<ConsentPresenter> presenter, Optional<String> locale);
}
