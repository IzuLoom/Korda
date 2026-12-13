package io.github.izuloom.korda.mxc.internal.spi;

import io.github.izuloom.korda.mxc.Mxc;
import io.github.izuloom.korda.mxc.internal.loading.NativeLibrary;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/** Once-installed same-module accessor; no reflection or client registry. */
public final class DevAccess {
  /** One time bridge from a public client to its borrowed Dev gateway. */
  private static final AtomicReference<Function<Mxc, DevGateway>> ACCESSOR =
      new AtomicReference<>();

  /** Prevents construction of the internal client accessor registry. */
  private DevAccess() {}

  /** Returns the loaded native cohort identity for validation by Dev APIs. */
  public static CohortIdentity cohort() {
    return NativeLibrary.cohort();
  }

  /** Borrows a Dev gateway from the supplied client without taking ownership of it. */
  public static DevGateway borrow(Mxc client) {
    Objects.requireNonNull(client, "client");
    Function<Mxc, DevGateway> accessor = ACCESSOR.get();
    if (accessor == null) throw new IllegalStateException("The client accessor is not initialized");
    return accessor.apply(client);
  }

  /** Installs the public client's accessor for internal Dev operations exactly once. */
  public static void installAccessor(Function<Mxc, DevGateway> accessor) {
    if (!ACCESSOR.compareAndSet(null, Objects.requireNonNull(accessor))) {
      throw new IllegalStateException("The client accessor is already installed");
    }
  }
}
