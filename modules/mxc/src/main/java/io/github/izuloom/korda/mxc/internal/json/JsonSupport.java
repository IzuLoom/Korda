package io.github.izuloom.korda.mxc.internal.json;

import io.github.izuloom.korda.mxc.config.JsonValue;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.function.Consumer;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.ObjectWriteContext;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.StreamWriteConstraints;
import tools.jackson.core.json.JsonFactory;

/** Bounded Jackson streaming support for the closed JSON algebra. */
public final class JsonSupport {
  /** Maximum UTF-8 byte length of a request sent to the native runtime. */
  public static final int REQUEST_LIMIT = 1048576;
  /** Maximum UTF-8 byte length of a generic JSON document. */
  public static final int GENERIC_LIMIT = 4194304;
  /** Configures bounded reading and writing, including duplicate key detection. */
  private static final JsonFactory FACTORY =
      JsonFactory.builder()
          .streamReadConstraints(
              StreamReadConstraints.builder()
                  .maxNestingDepth(64)
                  .maxStringLength(1048576)
                  .maxNameLength(1048576)
                  .maxNumberLength(1024)
                  .build())
          .streamWriteConstraints(StreamWriteConstraints.builder().maxNestingDepth(64).build())
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .build();

  /** Prevents construction of the bounded JSON utility. */
  private JsonSupport() {}

  /** Parses one bounded JSON value using the generic document budget. */
  public static JsonValue parse(String json) {
    return parse(json, GENERIC_LIMIT);
  }

  /** Parses one request under the request budget and validates its text for native execution. */
  public static JsonValue parseRequest(String json) {
    JsonValue value = parse(json, REQUEST_LIMIT);
    checkExecutionText(value);
    return value;
  }

  /** Parses a single UTF-8 budgeted document and rejects a leading BOM or trailing JSON tokens. */
  private static JsonValue parse(String json, int maximum) {
    Objects.requireNonNull(json, "json");
    Values.utf8Length(json, maximum);
    if (!json.isEmpty() && json.charAt(0) == '\ufeff') {
      throw new IllegalArgumentException("A leading BOM is not permitted");
    }
    try (JsonParser parser = FACTORY.createParser(ObjectReadContext.empty(), json)) {
      if (parser.nextToken() == null) {
        throw new IllegalArgumentException("A JSON value is required");
      }
      JsonValue value = read(parser, 0);
      if (parser.nextToken() != null) {
        throw new IllegalArgumentException("Trailing JSON roots are not permitted");
      }
      return value;
    } catch (RuntimeException failure) {
      // Parser diagnostics can retain raw tokens and duplicate-key contents in
      // their messages, causes and suppressed exceptions. Keep that graph private.
      throw new IllegalArgumentException("Invalid bounded JSON document");
    }
  }

  /** Decodes the current token and its descendants, enforcing the maximum container depth. */
  private static JsonValue read(JsonParser parser, int depth) {
    JsonToken token = parser.currentToken();
    if (token == JsonToken.START_OBJECT || token == JsonToken.START_ARRAY) {
      if (depth == 64) throw new IllegalArgumentException("JSON nesting exceeds 64 containers");
    }
    return switch (token) {
      case VALUE_NULL -> JsonValue.NullValue.INSTANCE;
      case VALUE_TRUE -> new JsonValue.BooleanValue(true);
      case VALUE_FALSE -> new JsonValue.BooleanValue(false);
      case VALUE_STRING -> new JsonValue.StringValue(Values.text(parser.getString(), true, false));
      case VALUE_NUMBER_INT, VALUE_NUMBER_FLOAT -> {
        String number = parser.getString();
        if (number.length() > 1024)
          throw new IllegalArgumentException("Number token exceeds 1024 characters");
        yield new JsonValue.NumberValue(new BigDecimal(number));
      }
      case START_ARRAY -> {
        var values = new ArrayList<JsonValue>();
        while (parser.nextToken() != JsonToken.END_ARRAY) {
          if (parser.currentToken() == null) throw new IllegalArgumentException("Incomplete array");
          values.add(read(parser, depth + 1));
        }
        yield new JsonValue.ArrayValue(values);
      }
      case START_OBJECT -> {
        var values = new LinkedHashMap<String, JsonValue>();
        while (parser.nextToken() != JsonToken.END_OBJECT) {
          if (parser.currentToken() != JsonToken.PROPERTY_NAME)
            throw new IllegalArgumentException("Expected object key");
          String name = Values.text(parser.currentName(), true, false);
          if (parser.nextToken() == null)
            throw new IllegalArgumentException("Missing object value");
          JsonValue value = read(parser, depth + 1);
          if (values.putIfAbsent(name, value) != null)
            throw new IllegalArgumentException("Duplicate object key");
        }
        yield new JsonValue.ObjectValue(values);
      }
      default -> throw new IllegalArgumentException("Unexpected JSON token");
    };
  }

  /** Walks strings and object keys to enforce text constraints on execution requests. */
  private static void checkExecutionText(JsonValue value) {
    switch (value) {
      case JsonValue.StringValue text -> Values.text(text.value(), false, false);
      case JsonValue.ArrayValue array -> array.values().forEach(JsonSupport::checkExecutionText);
      case JsonValue.ObjectValue object ->
          object
              .values()
              .forEach((name, child) -> {
                Values.text(name, false, false);
                if (!name.equals("_comment")) checkExecutionText(child);
              });
      default -> {}
    }
  }

  /** Encodes a JSON value within the supplied UTF-8 byte budget. */
  public static String write(JsonValue value, int maximum) {
    Objects.requireNonNull(value, "value");
    return generate(maximum, generator -> writeValue(generator, value, 0));
  }

  /** Runs a streaming JSON writer against a bounded output buffer and returns the encoded text. */
  public static String generate(int maximum, Consumer<JsonGenerator> writer) {
    LimitedOutput output = new LimitedOutput(maximum);
    try (JsonGenerator generator = FACTORY.createGenerator(ObjectWriteContext.empty(), output)) {
      writer.accept(generator);
    } catch (RuntimeException failure) {
      // Writer failures may carry policy values in their Throwable graph too.
      throw new IllegalArgumentException("Unable to encode bounded JSON document");
    }
    return output.bytes.toString(StandardCharsets.UTF_8);
  }

  /** Writes one value recursively while enforcing the maximum container depth. */
  public static void writeValue(JsonGenerator generator, JsonValue value, int depth) {
    if ((value instanceof JsonValue.ArrayValue || value instanceof JsonValue.ObjectValue)
        && depth == 64) {
      throw new IllegalArgumentException("JSON nesting exceeds 64 containers");
    }
    switch (value) {
      case JsonValue.NullValue ignored -> generator.writeNull();
      case JsonValue.BooleanValue booleanValue -> generator.writeBoolean(booleanValue.value());
      case JsonValue.StringValue string ->
          generator.writeString(Values.text(string.value(), true, false));
      case JsonValue.NumberValue number -> {
        String lexeme = number.value().toString();
        if (lexeme.length() > 1024)
          throw new IllegalArgumentException("Number token exceeds 1024 characters");
        generator.writeNumber(lexeme);
      }
      case JsonValue.ArrayValue array -> {
        generator.writeStartArray();
        for (JsonValue child : array.values()) writeValue(generator, child, depth + 1);
        generator.writeEndArray();
      }
      case JsonValue.ObjectValue object -> {
        generator.writeStartObject();
        object
            .values()
            .forEach((name, child) -> {
              generator.writeName(Values.text(name, true, false));
              writeValue(generator, child, depth + 1);
            });
        generator.writeEndObject();
      }
    }
  }

  /** Byte output that rejects an append before it exceeds the encoded document budget. */
  private static final class LimitedOutput extends OutputStream {
    private final int maximum;
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

    /** Sets the maximum number of encoded bytes the buffer can retain. */
    LimitedOutput(int maximum) {
      this.maximum = maximum;
    }

    /** Appends the low eight bits of a value after checking remaining capacity. */
    @Override
    public void write(int value) {
      requireCapacity(1);
      bytes.write(value);
    }

    /** Appends a valid byte array slice after checking remaining capacity. */
    @Override
    public void write(byte[] value, int offset, int length) {
      Objects.checkFromIndexSize(offset, length, value.length);
      requireCapacity(length);
      bytes.write(value, offset, length);
    }

    /** Rejects a write that would exceed the remaining UTF-8 byte budget. */
    private void requireCapacity(int length) {
      if (length > maximum - bytes.size())
        throw new IllegalArgumentException("Complete JSON document exceeds UTF-8 byte budget");
    }
  }
}
