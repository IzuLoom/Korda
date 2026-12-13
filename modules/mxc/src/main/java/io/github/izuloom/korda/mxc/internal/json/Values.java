package io.github.izuloom.korda.mxc.internal.json;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** Shared nonreflective value checks; this package is not exported. */
public final class Values {
  /** Prevents construction of the value validation utility. */
  private Values() {}

  /** Checks UTF-16 before counting encoded bytes or passing text to C. */
  public static String text(String value, boolean allowNul, boolean nonempty) {
    Objects.requireNonNull(value, "value");
    if (nonempty && value.isEmpty()) {
      throw new IllegalArgumentException("A nonempty value is required");
    }
    int bytes = utf8Length(value, 1048576);
    if (!allowNul && value.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("NUL is not valid in an execution value");
    }
    return value;
  }

  /** Counts exact UTF-8 length without allocating a proportional byte array. */
  public static int utf8Length(String value, int maximum) {
    Objects.requireNonNull(value, "value");
    long bytes = 0;
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (Character.isHighSurrogate(c)) {
        if (++i >= value.length() || !Character.isLowSurrogate(value.charAt(i))) {
          throw new IllegalArgumentException("Malformed UTF-16");
        }
        bytes += 4;
      } else if (Character.isLowSurrogate(c)) {
        throw new IllegalArgumentException("Malformed UTF-16");
      } else {
        bytes += c < 128 ? 1 : c < 2048 ? 2 : 3;
      }
      if (bytes > maximum) {
        throw new IllegalArgumentException("UTF-8 byte budget exceeded");
      }
    }
    return (int) bytes;
  }

  /** Validates path text while preserving the supplied lexical path. */
  public static Path path(Path path) {
    Objects.requireNonNull(path, "path");
    text(path.toString(), false, false);
    return path;
  }

  /** Validates a positive monotonic observation budget. */
  public static Duration duration(Duration value) {
    Objects.requireNonNull(value, "duration");
    if (value.isNegative() || value.isZero()) {
      throw new IllegalArgumentException("Duration must be positive");
    }
    try {
      value.toNanos();
    } catch (ArithmeticException exception) {
      throw new IllegalArgumentException("Duration exceeds signed nanoseconds", exception);
    }
    return value;
  }

  /** Checks an inclusive integer range. */
  public static int range(int value, int minimum, int maximum, String name) {
    if (value < minimum || value > maximum) {
      throw new IllegalArgumentException(name + " is outside its supported range");
    }
    return value;
  }

  /** Takes an insertion-ordered immutable snapshot, rejecting null entries. */
  public static <K, V> Map<K, V> immutableMap(Map<K, V> input) {
    Objects.requireNonNull(input, "input");
    Map<K, V> copy = new LinkedHashMap<>();
    input.forEach(
        (key, value) -> copy.put(Objects.requireNonNull(key), Objects.requireNonNull(value)));
    return Collections.unmodifiableMap(copy);
  }
}
