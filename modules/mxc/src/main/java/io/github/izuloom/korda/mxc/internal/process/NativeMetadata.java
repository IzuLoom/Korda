package io.github.izuloom.korda.mxc.internal.process;

import io.github.izuloom.korda.mxc.CaptureDenialsError;
import io.github.izuloom.korda.mxc.CaptureDenialsResult;
import io.github.izuloom.korda.mxc.ExecutionMetadata;
import io.github.izuloom.korda.mxc.config.JsonValue;
import io.github.izuloom.korda.mxc.internal.platform.JsonFields;
import io.github.izuloom.korda.mxc.internal.platform.PlatformQueries;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/** Known native metadata fields plus immutable unknown output extensions. */
public final class NativeMetadata {
    /** Prevents construction of the execution metadata decoder. */
    private NativeMetadata() {}
    /** Decodes known denial capture fields and preserves unrecognized native metadata. */
    public static ExecutionMetadata parse(String text) {
        Map<String, JsonValue> fields = new LinkedHashMap<>(JsonFields.object(PlatformQueries.parse(text)));
        Optional<CaptureDenialsResult> capture = Optional.empty();
        Optional<CaptureDenialsError> error = Optional.empty();
        JsonValue captureValue = fields.remove("captureDenials");
        if (captureValue != null && captureValue != JsonValue.NullValue.INSTANCE) {
            var object = JsonFields.object(captureValue);
            capture = Optional.of(new CaptureDenialsResult(Path.of(JsonFields.string(object.get("outputPath"))),
                    JsonFields.number(object.get("exitCode")).intValueExact(),
                    JsonFields.number(object.get("totalDenials")).toBigIntegerExact(),
                    JsonFields.bool(object.get("deniedResourcesTruncated")),
                    JsonFields.optionalString(object, "etlPath").map(Path::of)));
        }
        JsonValue errorValue = fields.remove("captureDenialsError");
        if (errorValue != null && errorValue != JsonValue.NullValue.INSTANCE) {
            var object = JsonFields.object(errorValue);
            error = Optional.of(new CaptureDenialsError(JsonFields.string(object.get("message")),
                    Path.of(JsonFields.string(object.get("etlPath")))));
        }
        return new ExecutionMetadata(capture, error, fields);
    }
}
