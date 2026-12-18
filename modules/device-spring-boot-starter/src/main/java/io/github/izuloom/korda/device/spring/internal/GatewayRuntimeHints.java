package io.github.izuloom.korda.device.spring.internal;

import io.github.izuloom.korda.device.spring.DeviceGateway;
import io.github.izuloom.korda.device.spring.DeviceGatewayAutoConfiguration;
import org.springframework.aot.hint.MemberCategory;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.aot.hint.TypeReference;

/**
 * Targeted Spring AOT {@link RuntimeHintsRegistrar} registering only the starter's auto-configuration
 * imports resource, {@link DeviceGatewayAutoConfiguration}, package-private {@code GatewayProperties},
 * and {@link DeviceGateway} for GraalVM Native Image execution.
 */
public final class GatewayRuntimeHints implements RuntimeHintsRegistrar {

    /** Creates the targeted starter runtime hints registrar. */
    public GatewayRuntimeHints() {}

    /**
     * Registers minimal targeted resource and reflection hints needed by Spring Boot 4.2 AOT.
     *
     * @param hints target runtime hints registry
     * @param classLoader application class loader
     */
    @Override
    public void registerHints(RuntimeHints hints, ClassLoader classLoader) {
        hints.resources().registerPattern("META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports");
        hints.reflection().registerType(
                DeviceGatewayAutoConfiguration.class,
                MemberCategory.INVOKE_DECLARED_CONSTRUCTORS,
                MemberCategory.INVOKE_DECLARED_METHODS);
        hints.reflection().registerType(
                TypeReference.of("io.github.izuloom.korda.device.spring.GatewayProperties"),
                MemberCategory.INVOKE_DECLARED_CONSTRUCTORS,
                MemberCategory.INVOKE_DECLARED_METHODS,
                MemberCategory.ACCESS_DECLARED_FIELDS);
        hints.reflection().registerType(DeviceGateway.class, MemberCategory.INVOKE_DECLARED_METHODS);
    }
}
