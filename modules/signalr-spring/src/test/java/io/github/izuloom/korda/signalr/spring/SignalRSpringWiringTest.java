package io.github.izuloom.korda.signalr.spring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.HubAccess;
import io.github.izuloom.korda.signalr.HubCall;
import io.github.izuloom.korda.signalr.HubEndpoint;
import io.github.izuloom.korda.signalr.HubIdentity;
import io.github.izuloom.korda.signalr.SignalRServer;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.core.env.MapPropertySource;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.HandlerMapping;

/**
 * Verifies Spring MVC and Spring Boot wiring, auto-configuration conditions, validation, and imports metadata.
 */
final class SignalRSpringWiringTest {

    /**
     * Verifies the Boot auto-configuration imports resource contains solely {@link SignalRAutoConfiguration}.
     *
     * @throws Exception if the resource cannot be read
     */
    @Test
    void autoConfigurationImportsContainsOnlySignalRAutoConfiguration() throws Exception {
        String resource = "META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports";
        try (InputStream in = SignalRAutoConfiguration.class.getClassLoader().getResourceAsStream(resource)) {
            assertNotNull(in, "Missing AutoConfiguration.imports resource");
            List<String> lines = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))
                    .lines()
                    .map(String::trim)
                    .filter(s -> !s.isEmpty() && !s.startsWith("#"))
                    .toList();
            assertEquals(List.of(SignalRAutoConfiguration.class.getName()), lines);
        }
    }

    /**
     * Verifies explicit MVC configuration creates one {@code signalRServer} and one {@code signalRHandlerMapping}
     * with order {@code -1} when endpoints are registered.
     */
    @Test
    void plainMvcRegistersSingleServerAndOrderMinusOneMapping() {
        try (AnnotationConfigWebApplicationContext ctx = new AnnotationConfigWebApplicationContext()) {
            ctx.setAllowBeanDefinitionOverriding(false);
            ctx.register(SingleHubMvcConfig.class);
            ctx.refresh();

            SignalRServer server = ctx.getBean("signalRServer", SignalRServer.class);
            HandlerMapping mapping = ctx.getBean("signalRHandlerMapping", HandlerMapping.class);
            assertNotNull(server);
            assertNotNull(mapping);
            assertTrue(mapping instanceof Ordered);
            assertEquals(-1, ((Ordered) mapping).getOrder());
            assertEquals(1, ctx.getBeansOfType(SignalRServer.class).size());
        }
    }

    /**
     * Verifies explicit MVC import fails startup when zero {@link HubEndpoint} beans exist.
     */
    @Test
    void explicitMvcImportFailsWithoutEndpoints() {
        try (AnnotationConfigWebApplicationContext ctx = new AnnotationConfigWebApplicationContext()) {
            ctx.setAllowBeanDefinitionOverriding(false);
            ctx.register(EmptyMvcConfig.class);
            assertThrows(BeanCreationException.class, ctx::refresh);
        }
    }

    /**
     * Verifies Boot auto-configuration activates when a {@link HubEndpoint} exists and backs off when absent or
     * disabled via {@code korda.signalr.enabled=false}.
     */
    @Test
    void bootAutoConfigurationConditionsActivateAndBackOff() {
        try (AnnotationConfigWebApplicationContext emptyCtx = new AnnotationConfigWebApplicationContext()) {
            emptyCtx.setAllowBeanDefinitionOverriding(false);
            emptyCtx.register(BootOnlyAutoConfig.class);
            emptyCtx.refresh();
            assertFalse(emptyCtx.containsBean("signalRServer"));
            assertFalse(emptyCtx.containsBean("signalRHandlerMapping"));
        }

        try (AnnotationConfigWebApplicationContext activeCtx = new AnnotationConfigWebApplicationContext()) {
            activeCtx.setAllowBeanDefinitionOverriding(false);
            activeCtx.register(SingleHubOnlyConfig.class, BootOnlyAutoConfig.class);
            activeCtx.refresh();
            assertTrue(activeCtx.containsBean("signalRServer"));
            assertTrue(activeCtx.containsBean("signalRHandlerMapping"));
        }

        try (AnnotationConfigWebApplicationContext disabledCtx = new AnnotationConfigWebApplicationContext()) {
            disabledCtx.setAllowBeanDefinitionOverriding(false);
            disabledCtx.getEnvironment()
                    .getPropertySources()
                    .addFirst(new MapPropertySource("test", Map.of("korda.signalr.enabled", "false")));
            disabledCtx.register(SingleHubOnlyConfig.class, BootOnlyAutoConfig.class);
            disabledCtx.refresh();
            assertFalse(disabledCtx.containsBean("signalRServer"));
            assertFalse(disabledCtx.containsBean("signalRHandlerMapping"));
        }
    }

    /**
     * Verifies query access token mode fails startup unless a custom {@link SignalRIdentityResolver} is supplied.
     */
    @Test
    void queryTokenModeRequiresCustomResolver() {
        try (AnnotationConfigWebApplicationContext ctx = new AnnotationConfigWebApplicationContext()) {
            ctx.setAllowBeanDefinitionOverriding(false);
            ctx.register(QueryTokenWithoutResolverConfig.class);
            assertThrows(Exception.class, ctx::refresh);
        }
    }

    /**
     * Creates a minimal hub endpoint at the specified path permitting authenticated connections.
     *
     * @param path canonical endpoint path
     * @return built hub endpoint
     */
    static HubEndpoint sampleEndpoint(String path) {
        return HubEndpoint.builder(path, new HubAccess() {
            /**
             * Allows authenticated callers only.
             *
             * @param p hub path
             * @param identity caller identity
             * @return {@code true} if authenticated
             */
            @Override
            public boolean allowConnection(String p, HubIdentity identity) {
                return identity.authenticated();
            }

            /**
             * Allows all invocations for admitted connections.
             *
             * @param call hub call context
             * @param target canonical target name
             * @return {@code true}
             */
            @Override
            public boolean allowInvocation(HubCall call, String target) {
                return true;
            }
        }).build();
    }

    /** Boot configuration importing solely {@link SignalRAutoConfiguration} via Boot's auto-configuration loader. */
    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration(SignalRAutoConfiguration.class)
    static class BootOnlyAutoConfig {

        /** Creates a Boot auto-configuration holder. */
        BootOnlyAutoConfig() {
        }
    }

    /** Plain MVC configuration importing {@link SignalRMvcConfiguration} with one hub endpoint. */
    @Configuration(proxyBeanMethods = false)
    @Import(SignalRMvcConfiguration.class)
    static class SingleHubMvcConfig {

        /**
         * Registers a sample {@code /chat} endpoint.
         *
         * @return hub endpoint
         */
        @Bean
        HubEndpoint chatEndpoint() {
            return sampleEndpoint("/chat");
        }
    }

    /** Plain MVC configuration importing {@link SignalRMvcConfiguration} with zero hub endpoints. */
    @Configuration(proxyBeanMethods = false)
    @Import(SignalRMvcConfiguration.class)
    static class EmptyMvcConfig {

        /** Creates an empty MVC configuration. */
        EmptyMvcConfig() {
        }
    }

    /** User configuration registering one hub endpoint without explicit MVC import. */
    @Configuration(proxyBeanMethods = false)
    static class SingleHubOnlyConfig {

        /**
         * Registers a sample {@code /chat} endpoint.
         *
         * @return hub endpoint
         */
        @Bean
        HubEndpoint chatEndpoint() {
            return sampleEndpoint("/chat");
        }
    }

    /** Configuration enabling query tokens without supplying a custom identity resolver. */
    @Configuration(proxyBeanMethods = false)
    @Import(SignalRMvcConfiguration.class)
    static class QueryTokenWithoutResolverConfig {

        /**
         * Registers a sample {@code /chat} endpoint.
         *
         * @return hub endpoint
         */
        @Bean
        HubEndpoint chatEndpoint() {
            return sampleEndpoint("/chat");
        }

        /**
         * Registers security settings enabling query access tokens.
         *
         * @return security configuration
         */
        @Bean
        SignalRSecurity security() {
            return new SignalRSecurity(Set.of(), false, true);
        }
    }

    /**
     * Verifies functional interface compatibility of {@link SignalRIdentityResolver}.
     *
     * @return fail-closed identity resolver
     */
    static SignalRIdentityResolver unusedResolverCheck() {
        return (req, token) -> Optional.empty();
    }
}
