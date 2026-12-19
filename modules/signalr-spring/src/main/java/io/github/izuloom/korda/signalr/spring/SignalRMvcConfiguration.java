package io.github.izuloom.korda.signalr.spring;

import org.springframework.context.annotation.Configuration;

/**
 * Plain Spring MVC configuration registering the SignalR server, exact route handler mapping, and bounded
 * worker lifecycle without depending on Spring Boot or enabling MVC automatically.
 */
@Configuration(proxyBeanMethods = false)
public class SignalRMvcConfiguration {

    /**
     * Creates a new plain Spring MVC SignalR configuration instance.
     */
    public SignalRMvcConfiguration() {
    }
}
