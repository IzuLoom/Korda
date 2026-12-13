import io.github.izuloom.korda.mxc.config.ClipboardPolicy;
import io.github.izuloom.korda.mxc.config.ContainerRequest;
import io.github.izuloom.korda.mxc.config.Containment;
import io.github.izuloom.korda.mxc.config.Environment;
import io.github.izuloom.korda.mxc.config.EnvironmentEntry;
import io.github.izuloom.korda.mxc.config.FilesystemPolicy;
import io.github.izuloom.korda.mxc.config.JsonValue;
import io.github.izuloom.korda.mxc.config.LegacyFallback;
import io.github.izuloom.korda.mxc.config.LifecyclePolicy;
import io.github.izuloom.korda.mxc.config.NetworkAction;
import io.github.izuloom.korda.mxc.config.NetworkEgress;
import io.github.izuloom.korda.mxc.config.NetworkIngress;
import io.github.izuloom.korda.mxc.config.NetworkPeer;
import io.github.izuloom.korda.mxc.config.NetworkPolicy;
import io.github.izuloom.korda.mxc.config.NetworkPort;
import io.github.izuloom.korda.mxc.config.NetworkProtocol;
import io.github.izuloom.korda.mxc.config.NetworkRule;
import io.github.izuloom.korda.mxc.config.NetworkRuntimeConfig;
import io.github.izuloom.korda.mxc.config.TelemetryOptions;
import io.github.izuloom.korda.mxc.config.UiPolicy;
import io.github.izuloom.korda.mxc.dev.DevContainerRequest;
import io.github.izuloom.korda.mxc.dev.ExactRequest;
import io.github.izuloom.korda.mxc.dev.JsonOptions;
import io.github.izuloom.korda.mxc.dev.TestFeature;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;

/** Product value/codec tests, shared verbatim by JVM and Native Image. */
public final class SchemaBehavior {
  private static int assertions;

  /** Keeps the test suite stateless apart from its assertion count. */
  private SchemaBehavior() {}

  /**
   * Counts and checks one codec assertion.
   *
   * @param condition the expected condition
   */
  private static void check(boolean condition) {
    assertions++;
    if (!condition) throw new AssertionError("Schema assertion " + assertions);
  }

  /**
   * Requires the supplied operation to reject invalid input.
   *
   * @param action the operation under test
   */
  private static void rejects(Runnable action) {
    assertions++;
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected construction rejection " + assertions);
  }

  /**
   * Reads the fields of an encoded JSON object.
   *
   * @param json a JSON object as text
   * @return the parsed object
   */
  private static JsonValue.ObjectValue object(String json) {
    return (JsonValue.ObjectValue) JsonValue.parse(json);
  }

  /**
   * Checks the behavior of codec values and public request builders.
   *
   * @param args unused command line arguments
   */
  public static void main(String[] args) {
    defaultsAndWire();
    exactAndUnicode();
    numericValues();
    diagnosticRedaction();
    budgets();
    System.out.println("SCHEMA_BEHAVIOR assertions=" + assertions);
  }

  /** Checks default values, builder validation and presence of serialized fields. */
  private static void defaultsAndWire() {
    ContainerRequest request = ContainerRequest.builder("printf '%s' 'a b'").build();
    check(request.containment().equals(Containment.process()));
    check(request.environment().equals(Environment.backendDefault()));
    check(request.timeoutMillis().isEmpty());
    check(!object(request.toJson()).values().containsKey("filesystem"));
    check(!request.toString().contains("printf"));
    var entries =
        new ArrayList<>(
            List.of(new EnvironmentEntry("A", "one"), new EnvironmentEntry("A", "two")));
    var replacement = Environment.replace(entries);
    entries.clear();
    check(replacement.entries().size() == 2);
    var built =
        request.toBuilder()
            .containment(Containment.lxc("ubuntu", "noble"))
            .containerId("example")
            .workingDirectory(Path.of("a/../b"))
            .environment(replacement)
            .timeoutMillis(4294967295L)
            .filesystem(
                new FilesystemPolicy(
                    Optional.of(List.of()),
                    Optional.empty(),
                    Optional.of(List.of(Path.of("/secret")))))
            .network(
                new NetworkPolicy(
                    Optional.of(
                        new NetworkEgress(
                            Optional.of(NetworkAction.DENY),
                            Optional.of(
                                List.of(
                                    new NetworkRule(
                                        Optional.of(List.of(NetworkPeer.of("127.0.0.0/8"))),
                                        Optional.of(
                                            List.of(
                                                new NetworkPort(
                                                    Optional.of(NetworkProtocol.TCP),
                                                    Optional.of(443),
                                                    Optional.of(444))))))),
                            Optional.of(List.of()))),
                    Optional.of(
                        new NetworkIngress(
                            Optional.of(NetworkAction.DENY), Optional.of(NetworkAction.ALLOW)))))
            .runtimeConfig(
                new NetworkRuntimeConfig(Optional.of(URI.create("http://127.0.0.1:3128"))))
            .ui(UiPolicy.defaults())
            .lifecycle(new LifecyclePolicy(Optional.of(false), Optional.of(true)))
            .telemetry(new TelemetryOptions(Optional.of(false)))
            .fallback(new LegacyFallback(Optional.of(false)))
            .schema(URI.create("https://example.invalid/schema"))
            .comment(JsonValue.NullValue.INSTANCE)
            .build();
    var body = object(built.toJson()).values();
    var process = ((JsonValue.ObjectValue) body.get("process")).values();
    check(process.get("cwd").equals(new JsonValue.StringValue(Path.of("a", "..", "b").toString())));
    check(process.get("timeout").equals(new JsonValue.NumberValue(new BigDecimal("4294967295"))));
    check(process.get("inheritDefaultEnv").equals(new JsonValue.BooleanValue(false)));
    check(
        ((JsonValue.ArrayValue) process.get("env"))
            .values()
            .equals(
                List.of(new JsonValue.StringValue("A=one"), new JsonValue.StringValue("A=two"))));
    check(body.get("_comment") == JsonValue.NullValue.INSTANCE);
    check(
        ((JsonValue.ObjectValue) body.get("filesystem"))
            .values()
            .get("readonlyPaths")
            .equals(new JsonValue.ArrayValue(List.of())));
    check(!((JsonValue.ObjectValue) body.get("filesystem")).values().containsKey("readwritePaths"));
    check(ExactRequest.from(built).json().equals(built.toJson()));
    check(built.toBuilder().build().equals(built));
    check(built.toBuilder().omitTimeoutMillis().build().timeoutMillis().isEmpty());
    check(request.toBuilder().timeout(Duration.ZERO).build().timeoutMillis().orElseThrow() == 0);
    rejects(() -> request.toBuilder().timeout(Duration.ofNanos(1)).build());
    rejects(() -> request.toBuilder().timeout(Duration.ofMillis(4294967296L)).build());
    rejects(() -> request.toBuilder().timeoutMillis(-1).build());
    rejects(
        () -> new NetworkPort(Optional.of(NetworkProtocol.ICMP), Optional.of(1), Optional.empty()));
    rejects(() -> new NetworkPort(Optional.empty(), Optional.empty(), Optional.of(2)));
    rejects(() -> new NetworkRule(Optional.of(List.of()), Optional.empty()));
    rejects(() -> new EnvironmentEntry("A=B", "x"));
    rejects(() -> new EnvironmentEntry("", "x"));
    for (ClipboardPolicy clipboard : ClipboardPolicy.values()) {
      check(
          object(
                  request.toBuilder()
                      .ui(
                          new UiPolicy(
                              Optional.of(false), Optional.of(clipboard), Optional.of(true)))
                      .build()
                      .toJson())
              .values()
              .containsKey("ui"));
    }
    for (NetworkProtocol protocol : NetworkProtocol.values()) {
      check(
          new NetworkPort(Optional.of(protocol), Optional.empty(), Optional.empty())
                  .protocol()
                  .orElseThrow()
              == protocol);
    }
    check(JsonOptions.defaults().experimental() == false);
    var dev = DevContainerRequest.of(request).withTest(new TestFeature(Optional.of("value")));
    check(dev.toExactRequest().version().equals("1.1.0-alpha"));
    check(object(dev.toExactRequest().json()).values().containsKey("test"));
  }

  /** Checks exact request identity, Unicode boundaries and retained object field order. */
  private static void exactAndUnicode() {
    String json = "{\"version\":\"1.0.0\",\"process\":{\"commandLine\":\"true\"}}";
    check(ExactRequest.of(json).equals(ExactRequest.of(json)));
    check(ExactRequest.of(json).hashCode() == ExactRequest.of(json).hashCode());
    check(!ExactRequest.of(json).equals(ExactRequest.of(" " + json)));
    check(
        !ExactRequest.of(json)
            .equals(
                ExactRequest.of("{\"process\":{\"commandLine\":\"true\"},\"version\":\"1.0.0\"}")));
    check(!ExactRequest.of(json).equals(ExactRequest.of(json.replace("1.0.0", "0.9.0-alpha"))));
    rejects(() -> ExactRequest.of(json.replace("1.0.0", "1.0")));
    rejects(() -> ExactRequest.of(json.replace("\"process\"", "\"unrecognizedSecurity\"")));
    rejects(() -> JsonValue.parse("{\"x\":1,\"x\":2}"));
    rejects(() -> JsonValue.parse("{} {}"));
    rejects(() -> JsonValue.parse("\ufeff{}"));
    rejects(() -> JsonValue.parse("\"\\ud800\""));
    rejects(() -> JsonValue.parse("\"" + '\ud800' + "\""));
    rejects(() -> ContainerRequest.builder("a\0b").build());
    check(
        ContainerRequest.builder("true")
            .comment(new JsonValue.StringValue("\0"))
            .build()
            .toJson()
            .contains("\\u0000"));
    check(JsonValue.parse("[\"🙂\",null,false,0]").toJson().equals("[\"🙂\",null,false,0]"));
    var map = new LinkedHashMap<String, JsonValue>();
    map.put("z", new JsonValue.BooleanValue(false));
    map.put("a", JsonValue.NullValue.INSTANCE);
    var value = new JsonValue.ObjectValue(map);
    map.clear();
    check(value.toJson().equals("{\"z\":false,\"a\":null}"));
  }

  /** Checks canonical numeric equality, hashing and malformed numeric input. */
  private static void numericValues() {
    for (String spelling : List.of("1", "1.0", "1.00")) {
      var number = new JsonValue.NumberValue(new BigDecimal(spelling));
      check(number.equals(new JsonValue.NumberValue(BigDecimal.ONE)));
      check(number.hashCode() == new JsonValue.NumberValue(BigDecimal.ONE).hashCode());
    }
    var zeroMin = new JsonValue.NumberValue(new BigDecimal(BigInteger.ZERO, Integer.MIN_VALUE));
    var zeroMax = new JsonValue.NumberValue(new BigDecimal(BigInteger.ZERO, Integer.MAX_VALUE));
    check(zeroMin.equals(zeroMax));
    check(zeroMin.hashCode() == zeroMax.hashCode());
    check(zeroMin.hashCode() == 0);
    check(zeroMax.hashCode() == 0);
    check(new JsonValue.NumberValue(BigDecimal.ONE).hashCode() == 31);
    check(new JsonValue.NumberValue(new BigDecimal("-1.00")).hashCode() == -31);
    check(new JsonValue.NumberValue(new BigDecimal("1.20")).hashCode() == 373);
    var extremeA = new JsonValue.NumberValue(new BigDecimal(BigInteger.TEN, Integer.MIN_VALUE));
    var extremeB =
        new JsonValue.NumberValue(new BigDecimal(BigInteger.valueOf(100), Integer.MIN_VALUE + 1));
    check(extremeA.equals(extremeB));
    check(extremeA.hashCode() == extremeB.hashCode());
    check(extremeA.hashCode() == -2147483617);
    check(new JsonValue.NumberValue(new BigDecimal(BigInteger.TEN, Integer.MAX_VALUE)).hashCode()
        == -2147483619);
    check(new JsonValue.NumberValue(new BigDecimal(BigInteger.TEN.negate(), Integer.MIN_VALUE)).hashCode()
        == 2147483617);
    check(
        new JsonValue.NumberValue(new BigDecimal("-1.00"))
            .equals(new JsonValue.NumberValue(new BigDecimal("-1"))));
    rejects(() -> JsonValue.parse("NaN"));
    rejects(() -> JsonValue.parse("01"));
    rejects(() -> JsonValue.parse("1e9999999999999999999"));
  }

  /** Checks that parse and serialization failures do not disclose request content. */
  private static void diagnosticRedaction() {
    String marker = "SECRET_JSON_DIAGNOSTIC_1327";
    redacted(() -> JsonValue.parse("{\"field\":" + marker + "}"), marker);
    redacted(() -> JsonValue.parse("{\"" + marker + "\":1,\"" + marker + "\":2}"), marker);
    String prefix = "{\"version\":\"1.0.0\",\"process\":{\"commandLine\":\"true\"},\"_comment\":";
    redacted(() -> ExactRequest.of(prefix + marker + "}"), marker);
    redacted(() -> ExactRequest.of(prefix + "{\"" + marker + "\":1,\"" + marker + "\":2}}"), marker);
    redacted(() -> io.github.izuloom.korda.mxc.internal.json.JsonSupport.generate(1024,
        generator -> { throw new IllegalArgumentException(marker); }), marker);
    redacted(() -> io.github.izuloom.korda.mxc.internal.json.JsonSupport.generate(1024,
        generator -> { throw new IllegalStateException(marker, new RuntimeException(marker)); }), marker);
  }

  /**
   * Checks the exception message, cause and rendered stack trace for the fixture secret.
   *
   * @param action the operation expected to fail
   * @param marker the secret fixture text
   */
  private static void redacted(Runnable action, String marker) {
    try {
      action.run();
    } catch (IllegalArgumentException failure) {
      check(!String.valueOf(failure.getMessage()).contains(marker));
      check(failure.getCause() == null && failure.getSuppressed().length == 0);
      var trace = new StringWriter();
      failure.printStackTrace(new PrintWriter(trace));
      check(!trace.toString().contains(marker));
      return;
    }
    throw new AssertionError("Expected a sanitized JSON rejection");
  }

  /** Checks nesting, numeric and request byte budgets at their exact limits. */
  private static void budgets() {
    check(JsonValue.parse("[".repeat(64) + "0" + "]".repeat(64)) instanceof JsonValue.ArrayValue);
    rejects(() -> JsonValue.parse("[".repeat(65) + "0" + "]".repeat(65)));
    check(JsonValue.parse("1" + "0".repeat(1023)) instanceof JsonValue.NumberValue);
    rejects(() -> JsonValue.parse("1" + "0".repeat(1024)));
    check(JsonValue.parse("0" + " ".repeat(4194303)) instanceof JsonValue.NumberValue);
    rejects(() -> JsonValue.parse("0" + " ".repeat(4194304)));
    String base =
        "{\"version\":\"1.0.0\",\"process\":{\"commandLine\":\"true\"},\"_comment\":\"\"}";
    String exact =
        base.substring(0, base.length() - 2) + "x".repeat(1048576 - base.length()) + "\"}";
    check(exact.getBytes(StandardCharsets.UTF_8).length == 1048576);
    check(ExactRequest.of(exact).json().equals(exact));
    rejects(() -> ExactRequest.of(exact + " "));
    ContainerRequest empty = ContainerRequest.builder("true").comment(new JsonValue.StringValue("")).build();
    int capacity = 1048576 - empty.toJson().getBytes(StandardCharsets.UTF_8).length;
    String body = "x".repeat(capacity);
    check(empty.toBuilder().comment(new JsonValue.StringValue(body)).build().toJson()
        .getBytes(StandardCharsets.UTF_8).length == 1048576);
    rejects(() -> empty.toBuilder().comment(new JsonValue.StringValue(body + "x")).build());
    var generic =
        new JsonValue.ArrayValue(
            List.of(
                new JsonValue.StringValue("a".repeat(600000)),
                new JsonValue.StringValue("b".repeat(600000))));
    check(JsonValue.parse(generic.toJson()).equals(generic));
    rejects(() -> ContainerRequest.builder("true").comment(generic).build());
    check(JsonValue.parse("\"" + "é".repeat(524288) + "\"") instanceof JsonValue.StringValue);
    rejects(() -> JsonValue.parse("\"" + "é".repeat(524289) + "\""));
    rejects(() -> JsonValue.parse("\"" + "x".repeat(1048577) + "\""));
  }
}
