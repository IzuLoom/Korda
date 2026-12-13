package io.github.izuloom.korda.mxc.internal.spi;

import java.util.Objects;

/** Validated exact text and separate execution permission, never a native address. */
public record ExactInvocation(String json, boolean experimental) {
  /** Stores an exact native JSON request and its experimental opt-in after checking the text reference. */
  public ExactInvocation {
    Objects.requireNonNull(json);
  }
}
