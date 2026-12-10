package io.github.izuloom.korda.mxc.internal.spi;

import io.github.izuloom.korda.mxc.Mxc;
import io.github.izuloom.korda.mxc.internal.loading.NativeLibrary;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/** Once-installed same-module accessor; no reflection or client registry. */
public final class DevAccess {
  private static final AtomicReference<Function<Mxc, DevGateway>> ACCESSOR =
      new AtomicReference<>();

  private DevAccess() {}

  public static CohortIdentity cohort() {
    return NativeLibrary.cohort();
  }

  public static DevGateway borrow(Mxc client) {
    Objects.requireNonNull(client, "client");
    Function<Mxc, DevGateway> accessor = ACCESSOR.get();
    if (accessor == null) throw new IllegalStateException("The client accessor is not initialized");
    return accessor.apply(client);
  }

  public static void installAccessor(Function<Mxc, DevGateway> accessor) {
    if (!ACCESSOR.compareAndSet(null, Objects.requireNonNull(accessor))) {
      throw new IllegalStateException("The client accessor is already installed");
    }
  }
}
