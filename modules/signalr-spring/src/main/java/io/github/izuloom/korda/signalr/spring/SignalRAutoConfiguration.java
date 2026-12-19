package io.github.izuloom.korda.signalr.spring;

import io.github.izuloom.korda.signalr.HubEndpoint;
import io.github.izuloom.korda.signalr.SignalRServer;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Import;

/**
 * Spring Boot servlet auto-configuration importing {@link SignalRMvcConfiguration} when at least one
 * {@link HubEndpoint} bean is present and neither a custom {@link SignalRServer} nor manual MVC configuration
 * is already registered.
 */
@AutoConfiguration
@Import(SignalRMvcConfiguration.class)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnClass(name = {
    "org.springframework.web.servlet.DispatcherServlet",
    "jakarta.servlet.AsyncContext",
    "io.github.izuloom.korda.signalr.SignalRServer"
})
@ConditionalOnBean(HubEndpoint.class)
@ConditionalOnMissingBean({SignalRServer.class, SignalRMvcConfiguration.class})
@ConditionalOnProperty(prefix = "korda.signalr", name = "enabled", havingValue = "true", matchIfMissing = true)
public class SignalRAutoConfiguration {

    /**
     * Creates a new Spring Boot SignalR auto-configuration instance.
     */
    public SignalRAutoConfiguration() {
    }
}
