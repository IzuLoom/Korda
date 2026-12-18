package io.github.izuloom.korda.mcp.device.internal;

import io.github.izuloom.korda.device.Method;
import io.github.izuloom.korda.mcp.device.DeviceInput;
import io.github.izuloom.korda.mcp.device.DeviceOutput;

/**
 * Holds the single frozen DEV-C01 {@link Method} definition for {@code mcp.invoke} v1 backed by
 * {@link DeviceInputCodec} and {@link DeviceOutputCodec}.
 */
public final class DeviceMethod {

    /** Shared immutable DEV-C01 method descriptor returned by {@code McpDeviceBridge.method()}. */
    public static final Method<DeviceInput, DeviceOutput> INSTANCE = new Method<>(
            "mcp",
            "invoke",
            1,
            "mcp.invoke",
            4,
            true,
            true,
            new DeviceInputCodec(),
            new DeviceOutputCodec());

    /** Prevents instantiation of this static method holder. */
    private DeviceMethod() {}
}
