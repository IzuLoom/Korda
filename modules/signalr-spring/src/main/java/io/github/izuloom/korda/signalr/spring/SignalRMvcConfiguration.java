package io.github.izuloom.korda.signalr.spring;

import io.github.izuloom.korda.signalr.SignalRServer;
import io.github.izuloom.korda.signalr.spring.internal.SignalRRuntime;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerMapping;

/**
 * Plain Spring MVC configuration registering the {@code signalRServer} bean, the order {@code -1}
 * {@code signalRHandlerMapping} bean, and their private bounded worker lifecycle without depending on
 * Spring Boot or enabling MVC automatically.
 */
@Configuration(proxyBeanMethods = false)
public class SignalRMvcConfiguration {

    /**
     * Creates a new plain Spring MVC SignalR configuration instance.
     */
    public SignalRMvcConfiguration() {
    }

    /**
     * Creates the private lifecycle owner that validates endpoints, optional beans, and exact MVC route collisions
     * and owns the three bounded worker pools.
     *
     * @param beanFactory owning Spring bean factory
     * @return initialized SignalR runtime owner
     */
    @Bean(name = "kordaSignalRRuntime")
    SignalRRuntime kordaSignalRRuntime(ListableBeanFactory beanFactory) {
        return new SignalRRuntime(beanFactory);
    }

    /**
     * Exposes the active {@link SignalRServer} managed by the private SignalR runtime.
     *
     * @param runtime private SignalR runtime owner
     * @return active {@link SignalRServer}
     */
    @Bean(name = "signalRServer", destroyMethod = "")
    SignalRServer signalRServer(SignalRRuntime runtime) {
        return runtime.server();
    }

    /**
     * Exposes the exact-match order {@code -1} {@link HandlerMapping} for registered SignalR hub routes.
     *
     * @param runtime private SignalR runtime owner
     * @return exact SignalR {@link HandlerMapping}
     */
    @Bean(name = "signalRHandlerMapping")
    HandlerMapping signalRHandlerMapping(SignalRRuntime runtime) {
        return runtime.handlerMapping();
    }
}
