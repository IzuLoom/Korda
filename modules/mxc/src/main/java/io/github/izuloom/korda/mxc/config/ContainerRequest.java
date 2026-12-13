package io.github.izuloom.korda.mxc.config;

import io.github.izuloom.korda.mxc.internal.json.Values;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Immutable stable 1.0.0 Linux request authoring value with complete common fields. Nonempty
 * commandLine; reject NUL/malformed UTF-16 in command, environment and ABI-bound path/text. Timeout
 * is an integer 0..4294967295 milliseconds; 0 requests no deadline. Do not normalize commandLine
 * into a new shell invocation.
 */
public final class ContainerRequest {
  /**
   * Compares this value to another for structural equality.
   *
   * @param other the object to compare, which may be {@code null}
   * @return {@code true} when the other object has the same value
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
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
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
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "ContainerRequest[redacted]";
  }

  /**
   * Exact upstream commandLine; Java does not add an extra shell or tokenize/requote it.
   *
   * @return exact upstream commandLine
   */
  public String commandLine() {
    return commandLine;
  }

  /**
   * {@return default Process, which resolves to Bubblewrap on Linux}
   */
  public Containment containment() {
    return containment;
  }

  /**
   * Optional caller-selected container identifier; native validates syntax and backend meaning.
   *
   * @return optional caller-selected container identifier
   */
  public Optional<String> containerId() {
    return containerId;
  }

  /**
   * Optional exact working directory; no automatic canonicalization.
   *
   * @return optional exact working directory
   */
  public Optional<Path> workingDirectory() {
    return workingDirectory;
  }

  /**
   * Default backend environment; replacement and overlay preserve ordered entries.
   *
   * @return default backend environment
   */
  public Environment environment() {
    return environment;
  }

  /**
   * Omitted uses the backend contract default; 0 means unlimited; maximum 4294967295.
   *
   * @return the execution timeout in milliseconds, or an empty optional for the backend default
   */
  public Optional<Long> timeoutMillis() {
    return timeoutMillis;
  }

  /**
   * {@return optional typed common filesystem policy}
   */
  public Optional<FilesystemPolicy> filesystem() {
    return filesystem;
  }

  /**
   * {@return optional typed directional network policy}
   */
  public Optional<NetworkPolicy> network() {
    return network;
  }

  /**
   * {@return optional runtime proxy object, separate from network restrictions}
   */
  public Optional<NetworkRuntimeConfig> runtimeConfig() {
    return runtimeConfig;
  }

  /**
   * Structurally retained UI intent. Every present object is rejected by Java Linux execution
   * preflight; upstream itself accepts and ignores it.
   *
   * @return structurally retained UI intent
   */
  public Optional<UiPolicy> ui() {
    return ui;
  }

  /**
   * {@return optional one-shot lifecycle choices}
   */
  public Optional<LifecyclePolicy> lifecycle() {
    return lifecycle;
  }

  /**
   * {@return optional instrumentation preference}
   */
  public Optional<TelemetryOptions> telemetry() {
    return telemetry;
  }

  /**
   * {@return optional legacy compatibility value with no runtime policy effect}
   */
  public Optional<LegacyFallback> fallback() {
    return fallback;
  }

  /**
   * Optional editor $schema annotation; it cannot alter the accepted version.
   *
   * @return optional editor $schema annotation
   */
  public Optional<URI> schema() {
    return schema;
  }

  /**
   * {@return optional arbitrary JSON annotation, including explicit JsonValue.NullValue}
   */
  public Optional<JsonValue> comment() {
    return comment;
  }

  /**
   * {@return the fixed stable exact contract version 1.0.0}
   */
  public String contractVersion() {
    return "1.0.0";
  }

  /**
   * Serializes the complete exact 1.0.0 document deterministically with omitted fields absent and
   * ordered environment/list values retained. Enforces the complete 1048576-byte UTF-8 request
   * limit and common depth/string/number budgets; excess throws IllegalArgumentException rather
   * than truncation. It does not load native code.
   *
   * @return the complete JSON document in the fixed stable contract
   */
  public String toJson() {
    return io.github.izuloom.korda.mxc.internal.json.RequestWriter.write(
        this, "1.0.0", Optional.empty());
  }

  /**
   * Creates a builder with Process containment, backend-default environment and every optional
   * field omitted.
   *
   * @param commandLine Required exact commandLine.
   * @return a new builder for the supplied command line with other fields at their defaults
   * @throws NullPointerException if {@code commandLine} is {@code null}
   */
  public static ContainerRequest.Builder builder(String commandLine) {
    return new Builder(commandLine);
  }

  /**
   * Returns an independent mutable copy of this request; no native resources are retained.
   *
   * @return an independent builder initialized to this request's values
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

  /**
   * Copies a builder's fields and validates the request's scalar constraints.
   *
   * @param builder the builder whose fields to copy
   * @throws IllegalArgumentException if the command, identifier, path, schema URI or timeout is
   *     invalid
   */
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
   * Mutable stable request builder with explicit omission methods. A builder owns mutable authoring
   * state; build returns an independent immutable snapshot. Reusing a builder never mutates an
   * earlier value. Builder instances are not thread-safe and must be confined or externally
   * synchronized.
   */
  public static final class Builder {
    /**
     * Sets {@code commandLine}.
     *
     * @param commandLine Exact upstream commandLine; Java does not add an extra shell or
     *     tokenize/requote it.
     * @return this builder
     * @throws NullPointerException if {@code commandLine} is {@code null}
     */
    public ContainerRequest.Builder commandLine(String commandLine) {
      this.commandLine = Objects.requireNonNull(commandLine);
      return this;
    }

    /**
     * Sets {@code containment}.
     *
     * @param containment Default Process, which resolves to Bubblewrap on Linux.
     * @return this builder
     * @throws NullPointerException if {@code containment} is {@code null}
     */
    public ContainerRequest.Builder containment(Containment containment) {
      this.containment = Objects.requireNonNull(containment);
      return this;
    }

    /**
     * Sets {@code containerId}.
     *
     * @param containerId Optional caller-selected container identifier; native validates syntax and
     *     backend meaning.
     * @return this builder
     * @throws NullPointerException if {@code containerId} is {@code null}
     */
    public ContainerRequest.Builder containerId(String containerId) {
      this.containerId = Optional.of(Objects.requireNonNull(containerId));
      return this;
    }

    /**
     * Omits {@code containerId}.
     *
     * @return this builder
     */
    public ContainerRequest.Builder omitContainerId() {
      containerId = Optional.empty();
      return this;
    }

    /**
     * Sets {@code workingDirectory}.
     *
     * @param workingDirectory Optional exact working directory; no automatic canonicalization.
     * @return this builder
     * @throws NullPointerException if {@code workingDirectory} is {@code null}
     */
    public ContainerRequest.Builder workingDirectory(Path workingDirectory) {
      this.workingDirectory = Optional.of(Objects.requireNonNull(workingDirectory));
      return this;
    }

    /**
     * Omits {@code workingDirectory}.
     *
     * @return this builder
     */
    public ContainerRequest.Builder omitWorkingDirectory() {
      workingDirectory = Optional.empty();
      return this;
    }

    /**
     * Sets {@code environment}.
     *
     * @param environment Default backend environment; replacement and overlay preserve ordered
     *     entries.
     * @return this builder
     * @throws NullPointerException if {@code environment} is {@code null}
     */
    public ContainerRequest.Builder environment(Environment environment) {
      this.environment = Objects.requireNonNull(environment);
      return this;
    }

    /**
     * Sets {@code timeoutMillis}.
     *
     * @param timeoutMillis Omitted uses the backend contract default; 0 means unlimited; maximum
     *     4294967295.
     * @return this builder
     */
    public ContainerRequest.Builder timeoutMillis(long timeoutMillis) {
      this.timeoutMillis = Optional.of(timeoutMillis);
      return this;
    }

    /**
     * Omits {@code timeoutMillis}.
     *
     * @return this builder
     */
    public ContainerRequest.Builder omitTimeoutMillis() {
      timeoutMillis = Optional.empty();
      return this;
    }

    /**
     * Sets {@code filesystem}.
     *
     * @param filesystem Optional typed common filesystem policy.
     * @return this builder
     * @throws NullPointerException if {@code filesystem} is {@code null}
     */
    public ContainerRequest.Builder filesystem(FilesystemPolicy filesystem) {
      this.filesystem = Optional.of(Objects.requireNonNull(filesystem));
      return this;
    }

    /**
     * Omits {@code filesystem}.
     *
     * @return this builder
     */
    public ContainerRequest.Builder omitFilesystem() {
      filesystem = Optional.empty();
      return this;
    }

    /**
     * Sets {@code network}.
     *
     * @param network Optional typed directional network policy.
     * @return this builder
     * @throws NullPointerException if {@code network} is {@code null}
     */
    public ContainerRequest.Builder network(NetworkPolicy network) {
      this.network = Optional.of(Objects.requireNonNull(network));
      return this;
    }

    /**
     * Omits {@code network}.
     *
     * @return this builder
     */
    public ContainerRequest.Builder omitNetwork() {
      network = Optional.empty();
      return this;
    }

    /**
     * Sets {@code runtimeConfig}.
     *
     * @param runtimeConfig Optional runtime proxy object, separate from network restrictions.
     * @return this builder
     * @throws NullPointerException if {@code runtimeConfig} is {@code null}
     */
    public ContainerRequest.Builder runtimeConfig(NetworkRuntimeConfig runtimeConfig) {
      this.runtimeConfig = Optional.of(Objects.requireNonNull(runtimeConfig));
      return this;
    }

    /**
     * Omits {@code runtimeConfig}.
     *
     * @return this builder
     */
    public ContainerRequest.Builder omitRuntimeConfig() {
      runtimeConfig = Optional.empty();
      return this;
    }

    /**
     * Sets {@code ui}.
     *
     * @param ui Structurally retained UI intent. Every present object is rejected by Java Linux
     *     execution preflight; upstream itself accepts and ignores it.
     * @return this builder
     * @throws NullPointerException if {@code ui} is {@code null}
     */
    public ContainerRequest.Builder ui(UiPolicy ui) {
      this.ui = Optional.of(Objects.requireNonNull(ui));
      return this;
    }

    /**
     * Omits {@code ui}.
     *
     * @return this builder
     */
    public ContainerRequest.Builder omitUi() {
      ui = Optional.empty();
      return this;
    }

    /**
     * Sets {@code lifecycle}.
     *
     * @param lifecycle Optional one-shot lifecycle choices.
     * @return this builder
     * @throws NullPointerException if {@code lifecycle} is {@code null}
     */
    public ContainerRequest.Builder lifecycle(LifecyclePolicy lifecycle) {
      this.lifecycle = Optional.of(Objects.requireNonNull(lifecycle));
      return this;
    }

    /**
     * Omits {@code lifecycle}.
     *
     * @return this builder
     */
    public ContainerRequest.Builder omitLifecycle() {
      lifecycle = Optional.empty();
      return this;
    }

    /**
     * Sets {@code telemetry}.
     *
     * @param telemetry Optional instrumentation preference.
     * @return this builder
     * @throws NullPointerException if {@code telemetry} is {@code null}
     */
    public ContainerRequest.Builder telemetry(TelemetryOptions telemetry) {
      this.telemetry = Optional.of(Objects.requireNonNull(telemetry));
      return this;
    }

    /**
     * Omits {@code telemetry}.
     *
     * @return this builder
     */
    public ContainerRequest.Builder omitTelemetry() {
      telemetry = Optional.empty();
      return this;
    }

    /**
     * Sets {@code fallback}.
     *
     * @param fallback Optional legacy compatibility value with no runtime policy effect.
     * @return this builder
     * @throws NullPointerException if {@code fallback} is {@code null}
     */
    public ContainerRequest.Builder fallback(LegacyFallback fallback) {
      this.fallback = Optional.of(Objects.requireNonNull(fallback));
      return this;
    }

    /**
     * Omits {@code fallback}.
     *
     * @return this builder
     */
    public ContainerRequest.Builder omitFallback() {
      fallback = Optional.empty();
      return this;
    }

    /**
     * Sets {@code schema}.
     *
     * @param schema Optional editor $schema annotation; it cannot alter the accepted version.
     * @return this builder
     * @throws NullPointerException if {@code schema} is {@code null}
     */
    public ContainerRequest.Builder schema(URI schema) {
      this.schema = Optional.of(Objects.requireNonNull(schema));
      return this;
    }

    /**
     * Omits {@code schema}.
     *
     * @return this builder
     */
    public ContainerRequest.Builder omitSchema() {
      schema = Optional.empty();
      return this;
    }

    /**
     * Sets {@code comment}.
     *
     * @param comment Optional arbitrary JSON annotation, including explicit JsonValue.NullValue.
     * @return this builder
     * @throws NullPointerException if {@code comment} is {@code null}
     */
    public ContainerRequest.Builder comment(JsonValue comment) {
      this.comment = Optional.of(Objects.requireNonNull(comment));
      return this;
    }

    /**
     * Omits {@code comment}.
     *
     * @return this builder
     */
    public ContainerRequest.Builder omitComment() {
      comment = Optional.empty();
      return this;
    }

    /**
     * Sets the native execution timeout after exact range and precision validation; rejects
     * submillisecond fractions rather than rounding. Zero disables the native deadline; use
     * omitTimeoutMillis() to preserve omission.
     *
     * @param timeout Nonnegative exact whole-millisecond duration in 0..4294967295 ms.
     * @return this builder
     * @throws NullPointerException if {@code timeout} is {@code null}
     * @throws IllegalArgumentException if the duration is negative, is fractional in milliseconds
     *     or cannot be represented in milliseconds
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
     * It does not claim the host can enforce the policy.
     *
     * @return the validated immutable request
     * @throws IllegalArgumentException if the request cannot be encoded under the stable schema or
     *     a scalar field is invalid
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

    /**
     * Creates a builder with the supplied exact command line.
     *
     * @param commandLine the command line passed to the native backend
     */
    private Builder(String commandLine) {
      this.commandLine = Objects.requireNonNull(commandLine);
    }

    /**
     * Copies the request's current fields into independent builder state.
     *
     * @param value the immutable request to edit
     */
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
