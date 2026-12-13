package io.github.izuloom.korda.mxc.config;

import io.github.izuloom.korda.mxc.internal.json.Values;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Immutable stable 1.0.0 Linux request authoring value with complete common fields. Validation:
 * Nonempty commandLine; reject NUL/malformed UTF-16 in command, environment and ABI-bound
 * path/text. Timeout is an integer 0..4294967295 milliseconds; 0 requests no deadline. Do not
 * normalize commandLine into a new shell invocation. Values own defensive immutable copies;
 * byte-array inputs and outputs are cloned. Collections preserve order, reject null members and are
 * unmodifiable. No native resource is retained. Immutable values may be freely shared across
 * threads.
 */
public final class ContainerRequest {
  /**
   * Uses structural value equality; arrays compare by content. Null and another type compare false.
   * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
   * preserve order, reject null members and are unmodifiable. No native resource is retained.
   * Immutable values may be freely shared across threads.
   *
   * @param other Compared object, including null.
   * @return the value described above
   */
  public boolean equals(@Nullable Object other) {
    return other instanceof ContainerRequest value
        && Objects.equals(commandLine, value.commandLine)
        && Objects.equals(containment, value.containment)
        && Objects.equals(containerId, value.containerId)
        && Objects.equals(workingDirectory, value.workingDirectory)
        && Objects.equals(environment, value.environment)
        && Objects.equals(timeoutMillis, value.timeoutMillis)
        && Objects.equals(filesystem, value.filesystem)
        && Objects.equals(network, value.network)
        && Objects.equals(runtimeConfig, value.runtimeConfig)
        && Objects.equals(ui, value.ui)
        && Objects.equals(lifecycle, value.lifecycle)
        && Objects.equals(telemetry, value.telemetry)
        && Objects.equals(fallback, value.fallback)
        && Objects.equals(schema, value.schema)
        && Objects.equals(comment, value.comment);
  }

  /**
   * Returns the structural hash corresponding to equals, using array content where applicable.
   * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
   * preserve order, reject null members and are unmodifiable. No native resource is retained.
   * Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public int hashCode() {
    return Objects.hash(
        commandLine,
        containment,
        containerId,
        workingDirectory,
        environment,
        timeoutMillis,
        filesystem,
        network,
        runtimeConfig,
        ui,
        lifecycle,
        telemetry,
        fallback,
        schema,
        comment);
  }

  /**
   * Returns a diagnostic type/shape summary without environment values, input/output bytes, JSON
   * contents or raw native messages. Values own defensive immutable copies; byte-array inputs and
   * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
   * native resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the value described above
   */
  public String toString() {
    return "ContainerRequest[redacted]";
  }

  /**
   * Exact upstream commandLine; Java does not add an extra shell or tokenize/requote it. Values own
   * defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve
   * order, reject null members and are unmodifiable. No native resource is retained. Immutable
   * values may be freely shared across threads.
   *
   * @return the value described above
   */
  public String commandLine() {
    return commandLine;
  }

  /**
   * Default Process, which resolves to Bubblewrap on Linux. Values own defensive immutable copies;
   * byte-array inputs and outputs are cloned. Collections preserve order, reject null members and
   * are unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @return the observed result described above
   */
  public Containment containment() {
    return containment;
  }

  /**
   * Optional caller-selected container identifier; native validates syntax and backend meaning.
   * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
   * preserve order, reject null members and are unmodifiable. No native resource is retained.
   * Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public Optional<String> containerId() {
    return containerId;
  }

  /**
   * Optional exact working directory; no automatic canonicalization. Values own defensive immutable
   * copies; byte-array inputs and outputs are cloned. Collections preserve order, reject null
   * members and are unmodifiable. No native resource is retained. Immutable values may be freely
   * shared across threads.
   *
   * @return the observed result described above
   */
  public Optional<Path> workingDirectory() {
    return workingDirectory;
  }

  /**
   * Default backend environment; replacement and overlay preserve ordered entries. Values own
   * defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve
   * order, reject null members and are unmodifiable. No native resource is retained. Immutable
   * values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public Environment environment() {
    return environment;
  }

  /**
   * Omitted uses the backend contract default; 0 means unlimited; maximum 4294967295. Values own
   * defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve
   * order, reject null members and are unmodifiable. No native resource is retained. Immutable
   * values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public Optional<Long> timeoutMillis() {
    return timeoutMillis;
  }

  /**
   * Optional typed common filesystem policy. Values own defensive immutable copies; byte-array
   * inputs and outputs are cloned. Collections preserve order, reject null members and are
   * unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @return the observed result described above
   */
  public Optional<FilesystemPolicy> filesystem() {
    return filesystem;
  }

  /**
   * Optional typed directional network policy. Values own defensive immutable copies; byte-array
   * inputs and outputs are cloned. Collections preserve order, reject null members and are
   * unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @return the observed result described above
   */
  public Optional<NetworkPolicy> network() {
    return network;
  }

  /**
   * Optional runtime proxy object, separate from network restrictions. Values own defensive
   * immutable copies; byte-array inputs and outputs are cloned. Collections preserve order, reject
   * null members and are unmodifiable. No native resource is retained. Immutable values may be
   * freely shared across threads.
   *
   * @return the observed result described above
   */
  public Optional<NetworkRuntimeConfig> runtimeConfig() {
    return runtimeConfig;
  }

  /**
   * Structurally retained UI intent. Every present object is rejected by Java Linux execution
   * preflight; upstream itself accepts and ignores it. Values own defensive immutable copies;
   * byte-array inputs and outputs are cloned. Collections preserve order, reject null members and
   * are unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @return the observed result described above
   */
  public Optional<UiPolicy> ui() {
    return ui;
  }

  /**
   * Optional one-shot lifecycle choices. Values own defensive immutable copies; byte-array inputs
   * and outputs are cloned. Collections preserve order, reject null members and are unmodifiable.
   * No native resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public Optional<LifecyclePolicy> lifecycle() {
    return lifecycle;
  }

  /**
   * Optional instrumentation preference. Values own defensive immutable copies; byte-array inputs
   * and outputs are cloned. Collections preserve order, reject null members and are unmodifiable.
   * No native resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public Optional<TelemetryOptions> telemetry() {
    return telemetry;
  }

  /**
   * Optional legacy compatibility value with no runtime policy effect. Values own defensive
   * immutable copies; byte-array inputs and outputs are cloned. Collections preserve order, reject
   * null members and are unmodifiable. No native resource is retained. Immutable values may be
   * freely shared across threads.
   *
   * @return the observed result described above
   */
  public Optional<LegacyFallback> fallback() {
    return fallback;
  }

  /**
   * Optional editor $schema annotation; it cannot alter the accepted version. Values own defensive
   * immutable copies; byte-array inputs and outputs are cloned. Collections preserve order, reject
   * null members and are unmodifiable. No native resource is retained. Immutable values may be
   * freely shared across threads.
   *
   * @return the observed result described above
   */
  public Optional<URI> schema() {
    return schema;
  }

  /**
   * Optional arbitrary JSON annotation, including explicit JsonValue.NullValue. Values own
   * defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve
   * order, reject null members and are unmodifiable. No native resource is retained. Immutable
   * values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public Optional<JsonValue> comment() {
    return comment;
  }

  /**
   * Returns the fixed stable exact contract version 1.0.0. Values own defensive immutable copies;
   * byte-array inputs and outputs are cloned. Collections preserve order, reject null members and
   * are unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @return the value described above
   */
  public String contractVersion() {
    return "1.0.0";
  }

  /**
   * Serializes the complete exact 1.0.0 document deterministically with omitted fields absent and
   * ordered environment/list values retained. Enforces the complete 1048576-byte UTF-8 request
   * limit and common depth/string/number budgets; excess throws IllegalArgumentException rather
   * than truncation. It does not load native code. Values own defensive immutable copies;
   * byte-array inputs and outputs are cloned. Collections preserve order, reject null members and
   * are unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @return the value described above
   */
  public String toJson() {
    return io.github.izuloom.korda.mxc.internal.json.RequestWriter.write(
        this, "1.0.0", Optional.empty());
  }

  /**
   * Creates a builder with Process containment, backend-default environment and every optional
   * field omitted. Values own defensive immutable copies; byte-array inputs and outputs are cloned.
   * Collections preserve order, reject null members and are unmodifiable. No native resource is
   * retained. Immutable values may be freely shared across threads.
   *
   * @param commandLine Required exact commandLine.
   * @return the observed result described above
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public static ContainerRequest.Builder builder(String commandLine) {
    return new Builder(commandLine);
  }

  /**
   * Returns an independent mutable copy of this request; no native resources are retained. Values
   * own defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve
   * order, reject null members and are unmodifiable. No native resource is retained. Immutable
   * values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public ContainerRequest.Builder toBuilder() {
    return new Builder(this);
  }

  private final String commandLine;
  private final Containment containment;
  private final Optional<String> containerId;
  private final Optional<Path> workingDirectory;
  private final Environment environment;
  private final Optional<Long> timeoutMillis;
  private final Optional<FilesystemPolicy> filesystem;
  private final Optional<NetworkPolicy> network;
  private final Optional<NetworkRuntimeConfig> runtimeConfig;
  private final Optional<UiPolicy> ui;
  private final Optional<LifecyclePolicy> lifecycle;
  private final Optional<TelemetryOptions> telemetry;
  private final Optional<LegacyFallback> fallback;
  private final Optional<URI> schema;
  private final Optional<JsonValue> comment;

  private ContainerRequest(Builder builder) {
    this.commandLine = builder.commandLine;
    this.containment = builder.containment;
    this.containerId = builder.containerId;
    this.workingDirectory = builder.workingDirectory;
    this.environment = builder.environment;
    this.timeoutMillis = builder.timeoutMillis;
    this.filesystem = builder.filesystem;
    this.network = builder.network;
    this.runtimeConfig = builder.runtimeConfig;
    this.ui = builder.ui;
    this.lifecycle = builder.lifecycle;
    this.telemetry = builder.telemetry;
    this.fallback = builder.fallback;
    this.schema = builder.schema;
    this.comment = builder.comment;
    Values.text(commandLine, false, true);
    containerId.ifPresent(x -> Values.text(x, false, false));
    workingDirectory.ifPresent(Values::path);
    schema.ifPresent(x -> Values.text(x.toString(), false, false));
    if (timeoutMillis.isPresent() && (timeoutMillis.get() < 0 || timeoutMillis.get() > 4294967295L))
      throw new IllegalArgumentException("Timeout outside uint32");
  }

  /**
   * Mutable stable request builder with explicit omission methods. Validation: Non-null and
   * immutable-value rules apply. A builder owns mutable authoring state; build returns an
   * independent immutable snapshot. Reusing a builder never mutates an earlier value. Builder
   * instances are not thread-safe and must be confined or externally synchronized.
   */
  public static final class Builder {
    /**
     * Sets commandLine. Exact upstream commandLine; Java does not add an extra shell or
     * tokenize/requote it. A builder owns mutable authoring state; build returns an independent
     * immutable snapshot. Reusing a builder never mutates an earlier value. Builder instances are
     * not thread-safe and must be confined or externally synchronized.
     *
     * @param commandLine Exact upstream commandLine; Java does not add an extra shell or
     *     tokenize/requote it.
     * @return the observed result described above
     * @throws NullPointerException if a non-null argument or collection element is null
     * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
     *     violated
     */
    public ContainerRequest.Builder commandLine(String commandLine) {
      this.commandLine = Objects.requireNonNull(commandLine);
      return this;
    }

    /**
     * Sets containment. Default Process, which resolves to Bubblewrap on Linux. A builder owns
     * mutable authoring state; build returns an independent immutable snapshot. Reusing a builder
     * never mutates an earlier value. Builder instances are not thread-safe and must be confined or
     * externally synchronized.
     *
     * @param containment Default Process, which resolves to Bubblewrap on Linux.
     * @return the observed result described above
     * @throws NullPointerException if a non-null argument or collection element is null
     * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
     *     violated
     */
    public ContainerRequest.Builder containment(Containment containment) {
      this.containment = Objects.requireNonNull(containment);
      return this;
    }

    /**
     * Sets containerId. Optional caller-selected container identifier; native validates syntax and
     * backend meaning. A builder owns mutable authoring state; build returns an independent
     * immutable snapshot. Reusing a builder never mutates an earlier value. Builder instances are
     * not thread-safe and must be confined or externally synchronized.
     *
     * @param containerId Optional caller-selected container identifier; native validates syntax and
     *     backend meaning.
     * @return the observed result described above
     * @throws NullPointerException if a non-null argument or collection element is null
     * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
     *     violated
     */
    public ContainerRequest.Builder containerId(String containerId) {
      this.containerId = Optional.of(Objects.requireNonNull(containerId));
      return this;
    }

    /**
     * Resets containerId to omission, without changing other fields. A builder owns mutable
     * authoring state; build returns an independent immutable snapshot. Reusing a builder never
     * mutates an earlier value. Builder instances are not thread-safe and must be confined or
     * externally synchronized.
     *
     * @return the observed result described above
     */
    public ContainerRequest.Builder omitContainerId() {
      containerId = Optional.empty();
      return this;
    }

    /**
     * Sets workingDirectory. Optional exact working directory; no automatic canonicalization. A
     * builder owns mutable authoring state; build returns an independent immutable snapshot.
     * Reusing a builder never mutates an earlier value. Builder instances are not thread-safe and
     * must be confined or externally synchronized.
     *
     * @param workingDirectory Optional exact working directory; no automatic canonicalization.
     * @return the observed result described above
     * @throws NullPointerException if a non-null argument or collection element is null
     * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
     *     violated
     */
    public ContainerRequest.Builder workingDirectory(Path workingDirectory) {
      this.workingDirectory = Optional.of(Objects.requireNonNull(workingDirectory));
      return this;
    }

    /**
     * Resets workingDirectory to omission, without changing other fields. A builder owns mutable
     * authoring state; build returns an independent immutable snapshot. Reusing a builder never
     * mutates an earlier value. Builder instances are not thread-safe and must be confined or
     * externally synchronized.
     *
     * @return the observed result described above
     */
    public ContainerRequest.Builder omitWorkingDirectory() {
      workingDirectory = Optional.empty();
      return this;
    }

    /**
     * Sets environment. Default backend environment; replacement and overlay preserve ordered
     * entries. A builder owns mutable authoring state; build returns an independent immutable
     * snapshot. Reusing a builder never mutates an earlier value. Builder instances are not
     * thread-safe and must be confined or externally synchronized.
     *
     * @param environment Default backend environment; replacement and overlay preserve ordered
     *     entries.
     * @return the observed result described above
     * @throws NullPointerException if a non-null argument or collection element is null
     * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
     *     violated
     */
    public ContainerRequest.Builder environment(Environment environment) {
      this.environment = Objects.requireNonNull(environment);
      return this;
    }

    /**
     * Sets timeoutMillis. Omitted uses the backend contract default; 0 means unlimited; maximum
     * 4294967295. A builder owns mutable authoring state; build returns an independent immutable
     * snapshot. Reusing a builder never mutates an earlier value. Builder instances are not
     * thread-safe and must be confined or externally synchronized.
     *
     * @param timeoutMillis Omitted uses the backend contract default; 0 means unlimited; maximum
     *     4294967295.
     * @return the observed result described above
     * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
     *     violated
     */
    public ContainerRequest.Builder timeoutMillis(long timeoutMillis) {
      this.timeoutMillis = Optional.of(timeoutMillis);
      return this;
    }

    /**
     * Resets timeoutMillis to omission, without changing other fields. A builder owns mutable
     * authoring state; build returns an independent immutable snapshot. Reusing a builder never
     * mutates an earlier value. Builder instances are not thread-safe and must be confined or
     * externally synchronized.
     *
     * @return the observed result described above
     */
    public ContainerRequest.Builder omitTimeoutMillis() {
      timeoutMillis = Optional.empty();
      return this;
    }

    /**
     * Sets filesystem. Optional typed common filesystem policy. A builder owns mutable authoring
     * state; build returns an independent immutable snapshot. Reusing a builder never mutates an
     * earlier value. Builder instances are not thread-safe and must be confined or externally
     * synchronized.
     *
     * @param filesystem Optional typed common filesystem policy.
     * @return the observed result described above
     * @throws NullPointerException if a non-null argument or collection element is null
     * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
     *     violated
     */
    public ContainerRequest.Builder filesystem(FilesystemPolicy filesystem) {
      this.filesystem = Optional.of(Objects.requireNonNull(filesystem));
      return this;
    }

    /**
     * Resets filesystem to omission, without changing other fields. A builder owns mutable
     * authoring state; build returns an independent immutable snapshot. Reusing a builder never
     * mutates an earlier value. Builder instances are not thread-safe and must be confined or
     * externally synchronized.
     *
     * @return the observed result described above
     */
    public ContainerRequest.Builder omitFilesystem() {
      filesystem = Optional.empty();
      return this;
    }

    /**
     * Sets network. Optional typed directional network policy. A builder owns mutable authoring
     * state; build returns an independent immutable snapshot. Reusing a builder never mutates an
     * earlier value. Builder instances are not thread-safe and must be confined or externally
     * synchronized.
     *
     * @param network Optional typed directional network policy.
     * @return the observed result described above
     * @throws NullPointerException if a non-null argument or collection element is null
     * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
     *     violated
     */
    public ContainerRequest.Builder network(NetworkPolicy network) {
      this.network = Optional.of(Objects.requireNonNull(network));
      return this;
    }

    /**
     * Resets network to omission, without changing other fields. A builder owns mutable authoring
     * state; build returns an independent immutable snapshot. Reusing a builder never mutates an
     * earlier value. Builder instances are not thread-safe and must be confined or externally
     * synchronized.
     *
     * @return the observed result described above
     */
    public ContainerRequest.Builder omitNetwork() {
      network = Optional.empty();
      return this;
    }

    /**
     * Sets runtimeConfig. Optional runtime proxy object, separate from network restrictions. A
     * builder owns mutable authoring state; build returns an independent immutable snapshot.
     * Reusing a builder never mutates an earlier value. Builder instances are not thread-safe and
     * must be confined or externally synchronized.
     *
     * @param runtimeConfig Optional runtime proxy object, separate from network restrictions.
     * @return the observed result described above
     * @throws NullPointerException if a non-null argument or collection element is null
     * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
     *     violated
     */
    public ContainerRequest.Builder runtimeConfig(NetworkRuntimeConfig runtimeConfig) {
      this.runtimeConfig = Optional.of(Objects.requireNonNull(runtimeConfig));
      return this;
    }

    /**
     * Resets runtimeConfig to omission, without changing other fields. A builder owns mutable
     * authoring state; build returns an independent immutable snapshot. Reusing a builder never
     * mutates an earlier value. Builder instances are not thread-safe and must be confined or
     * externally synchronized.
     *
     * @return the observed result described above
     */
    public ContainerRequest.Builder omitRuntimeConfig() {
      runtimeConfig = Optional.empty();
      return this;
    }

    /**
     * Sets ui. Structurally retained UI intent. Every present object is rejected by Java Linux
     * execution preflight; upstream itself accepts and ignores it. A builder owns mutable authoring
     * state; build returns an independent immutable snapshot. Reusing a builder never mutates an
     * earlier value. Builder instances are not thread-safe and must be confined or externally
     * synchronized.
     *
     * @param ui Structurally retained UI intent. Every present object is rejected by Java Linux
     *     execution preflight; upstream itself accepts and ignores it.
     * @return the observed result described above
     * @throws NullPointerException if a non-null argument or collection element is null
     * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
     *     violated
     */
    public ContainerRequest.Builder ui(UiPolicy ui) {
      this.ui = Optional.of(Objects.requireNonNull(ui));
      return this;
    }

    /**
     * Resets ui to omission, without changing other fields. A builder owns mutable authoring state;
     * build returns an independent immutable snapshot. Reusing a builder never mutates an earlier
     * value. Builder instances are not thread-safe and must be confined or externally synchronized.
     *
     * @return the observed result described above
     */
    public ContainerRequest.Builder omitUi() {
      ui = Optional.empty();
      return this;
    }

    /**
     * Sets lifecycle. Optional one-shot lifecycle choices. A builder owns mutable authoring state;
     * build returns an independent immutable snapshot. Reusing a builder never mutates an earlier
     * value. Builder instances are not thread-safe and must be confined or externally synchronized.
     *
     * @param lifecycle Optional one-shot lifecycle choices.
     * @return the observed result described above
     * @throws NullPointerException if a non-null argument or collection element is null
     * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
     *     violated
     */
    public ContainerRequest.Builder lifecycle(LifecyclePolicy lifecycle) {
      this.lifecycle = Optional.of(Objects.requireNonNull(lifecycle));
      return this;
    }

    /**
     * Resets lifecycle to omission, without changing other fields. A builder owns mutable authoring
     * state; build returns an independent immutable snapshot. Reusing a builder never mutates an
     * earlier value. Builder instances are not thread-safe and must be confined or externally
     * synchronized.
     *
     * @return the observed result described above
     */
    public ContainerRequest.Builder omitLifecycle() {
      lifecycle = Optional.empty();
      return this;
    }

    /**
     * Sets telemetry. Optional instrumentation preference. A builder owns mutable authoring state;
     * build returns an independent immutable snapshot. Reusing a builder never mutates an earlier
     * value. Builder instances are not thread-safe and must be confined or externally synchronized.
     *
     * @param telemetry Optional instrumentation preference.
     * @return the observed result described above
     * @throws NullPointerException if a non-null argument or collection element is null
     * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
     *     violated
     */
    public ContainerRequest.Builder telemetry(TelemetryOptions telemetry) {
      this.telemetry = Optional.of(Objects.requireNonNull(telemetry));
      return this;
    }

    /**
     * Resets telemetry to omission, without changing other fields. A builder owns mutable authoring
     * state; build returns an independent immutable snapshot. Reusing a builder never mutates an
     * earlier value. Builder instances are not thread-safe and must be confined or externally
     * synchronized.
     *
     * @return the observed result described above
     */
    public ContainerRequest.Builder omitTelemetry() {
      telemetry = Optional.empty();
      return this;
    }

    /**
     * Sets fallback. Optional legacy compatibility value with no runtime policy effect. A builder
     * owns mutable authoring state; build returns an independent immutable snapshot. Reusing a
     * builder never mutates an earlier value. Builder instances are not thread-safe and must be
     * confined or externally synchronized.
     *
     * @param fallback Optional legacy compatibility value with no runtime policy effect.
     * @return the observed result described above
     * @throws NullPointerException if a non-null argument or collection element is null
     * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
     *     violated
     */
    public ContainerRequest.Builder fallback(LegacyFallback fallback) {
      this.fallback = Optional.of(Objects.requireNonNull(fallback));
      return this;
    }

    /**
     * Resets fallback to omission, without changing other fields. A builder owns mutable authoring
     * state; build returns an independent immutable snapshot. Reusing a builder never mutates an
     * earlier value. Builder instances are not thread-safe and must be confined or externally
     * synchronized.
     *
     * @return the observed result described above
     */
    public ContainerRequest.Builder omitFallback() {
      fallback = Optional.empty();
      return this;
    }

    /**
     * Sets schema. Optional editor $schema annotation; it cannot alter the accepted version. A
     * builder owns mutable authoring state; build returns an independent immutable snapshot.
     * Reusing a builder never mutates an earlier value. Builder instances are not thread-safe and
     * must be confined or externally synchronized.
     *
     * @param schema Optional editor $schema annotation; it cannot alter the accepted version.
     * @return the observed result described above
     * @throws NullPointerException if a non-null argument or collection element is null
     * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
     *     violated
     */
    public ContainerRequest.Builder schema(URI schema) {
      this.schema = Optional.of(Objects.requireNonNull(schema));
      return this;
    }

    /**
     * Resets schema to omission, without changing other fields. A builder owns mutable authoring
     * state; build returns an independent immutable snapshot. Reusing a builder never mutates an
     * earlier value. Builder instances are not thread-safe and must be confined or externally
     * synchronized.
     *
     * @return the observed result described above
     */
    public ContainerRequest.Builder omitSchema() {
      schema = Optional.empty();
      return this;
    }

    /**
     * Sets comment. Optional arbitrary JSON annotation, including explicit JsonValue.NullValue. A
     * builder owns mutable authoring state; build returns an independent immutable snapshot.
     * Reusing a builder never mutates an earlier value. Builder instances are not thread-safe and
     * must be confined or externally synchronized.
     *
     * @param comment Optional arbitrary JSON annotation, including explicit JsonValue.NullValue.
     * @return the observed result described above
     * @throws NullPointerException if a non-null argument or collection element is null
     * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
     *     violated
     */
    public ContainerRequest.Builder comment(JsonValue comment) {
      this.comment = Optional.of(Objects.requireNonNull(comment));
      return this;
    }

    /**
     * Resets comment to omission, without changing other fields. A builder owns mutable authoring
     * state; build returns an independent immutable snapshot. Reusing a builder never mutates an
     * earlier value. Builder instances are not thread-safe and must be confined or externally
     * synchronized.
     *
     * @return the observed result described above
     */
    public ContainerRequest.Builder omitComment() {
      comment = Optional.empty();
      return this;
    }

    /**
     * Sets the native execution timeout after exact range and precision validation; rejects
     * submillisecond fractions rather than rounding. Zero disables the native deadline; use
     * omitTimeoutMillis() to preserve omission. A builder owns mutable authoring state; build
     * returns an independent immutable snapshot. Reusing a builder never mutates an earlier value.
     * Builder instances are not thread-safe and must be confined or externally synchronized.
     *
     * @param timeout Nonnegative exact whole-millisecond duration in 0..4294967295 ms.
     * @return the observed result described above
     * @throws NullPointerException if a non-null argument or collection element is null
     * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
     *     violated
     */
    public ContainerRequest.Builder timeout(Duration timeout) {
      Objects.requireNonNull(timeout);
      if (timeout.isNegative() || timeout.getNano() % 1000000 != 0)
        throw new IllegalArgumentException("Timeout must be exact nonnegative milliseconds");
      try {
        return timeoutMillis(timeout.toMillis());
      } catch (ArithmeticException failure) {
        throw new IllegalArgumentException("Timeout overflow", failure);
      }
    }

    /**
     * Validates scalar/structural invariants and returns an independent immutable stable request.
     * It does not claim the host can enforce the policy. A builder owns mutable authoring state;
     * build returns an independent immutable snapshot. Reusing a builder never mutates an earlier
     * value. Builder instances are not thread-safe and must be confined or externally synchronized.
     *
     * @return the observed result described above
     */
    public ContainerRequest build() {
      ContainerRequest result = new ContainerRequest(this);
      result.toJson();
      return result;
    }

    private String commandLine;
    private Containment containment = Containment.process();
    private Optional<String> containerId = Optional.empty();
    private Optional<Path> workingDirectory = Optional.empty();
    private Environment environment = Environment.backendDefault();
    private Optional<Long> timeoutMillis = Optional.empty();
    private Optional<FilesystemPolicy> filesystem = Optional.empty();
    private Optional<NetworkPolicy> network = Optional.empty();
    private Optional<NetworkRuntimeConfig> runtimeConfig = Optional.empty();
    private Optional<UiPolicy> ui = Optional.empty();
    private Optional<LifecyclePolicy> lifecycle = Optional.empty();
    private Optional<TelemetryOptions> telemetry = Optional.empty();
    private Optional<LegacyFallback> fallback = Optional.empty();
    private Optional<URI> schema = Optional.empty();
    private Optional<JsonValue> comment = Optional.empty();

    private Builder(String commandLine) {
      this.commandLine = Objects.requireNonNull(commandLine);
    }

    private Builder(ContainerRequest value) {
      this.commandLine = value.commandLine;
      this.containment = value.containment;
      this.containerId = value.containerId;
      this.workingDirectory = value.workingDirectory;
      this.environment = value.environment;
      this.timeoutMillis = value.timeoutMillis;
      this.filesystem = value.filesystem;
      this.network = value.network;
      this.runtimeConfig = value.runtimeConfig;
      this.ui = value.ui;
      this.lifecycle = value.lifecycle;
      this.telemetry = value.telemetry;
      this.fallback = value.fallback;
      this.schema = value.schema;
      this.comment = value.comment;
    }
  }
}
