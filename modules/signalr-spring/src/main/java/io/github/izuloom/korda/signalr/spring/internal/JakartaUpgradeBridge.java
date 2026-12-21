package io.github.izuloom.korda.signalr.spring.internal;

import io.github.izuloom.korda.signalr.spi.SocketListener;
import io.github.izuloom.korda.signalr.spi.SocketWriter;
import io.github.izuloom.korda.signalr.spring.SignalRSecurity;
import jakarta.servlet.ServletContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;

/**
 * Classloader-safe indirection preventing any link-time reference to {@code jakarta.websocket.*} outside
 * {@link JakartaUpgrade}.
 */
final class JakartaUpgradeBridge {

    private static final String SERVER_CONTAINER_CLASS = "jakarta.websocket.server.ServerContainer";

    /** Prevents instantiation of this static bridge utility. */
    private JakartaUpgradeBridge() {
    }

    /**
     * Checks both the Servlet context attribute and classloader presence for Jakarta WebSocket server support
     * without triggering class loading of {@link JakartaUpgrade}.
     *
     * @param servletContext Servlet context associated with the current request
     * @return {@code true} if Jakarta WebSocket upgrades are supported on this container
     */
    static boolean isAvailable(ServletContext servletContext) {
        if (servletContext == null) {
            return false;
        }
        Object attr = servletContext.getAttribute(SERVER_CONTAINER_CLASS);
        if (attr == null) {
            return false;
        }
        try {
            Class<?> containerClass = Class.forName(
                    SERVER_CONTAINER_CLASS, false, JakartaUpgradeBridge.class.getClassLoader());
            return containerClass.isInstance(attr);
        } catch (ClassNotFoundException | LinkageError ignored) {
            return false;
        }
    }

    /**
     * Delegates an accepted HTTP/1.1 WebSocket upgrade synchronously to {@link JakartaUpgrade} after verifying
     * container availability.
     *
     * @param request incoming Servlet request
     * @param response incoming Servlet response
     * @param canonicalPath canonical hub route path {@code P}
     * @param listener server-supplied WebSocket callback listener
     * @param approvedOrigin canonical approved {@code Origin}, or {@code null} if no {@code Origin} header was sent
     * @param security configured browser security policy
     * @param ioExecutor bounded blocking I/O executor for close handshakes
     * @param scheduler bounded scheduler for the 5-second close grace deadline
     * @param onAbortableRegistered callback registering an abort hook for runtime shutdown tracking
     * @param onTerminal callback removing the abort hook upon socket termination
     * @return completion stage yielding the active {@link SocketWriter} on open
     */
    static CompletionStage<SocketWriter> upgrade(
            HttpServletRequest request,
            HttpServletResponse response,
            String canonicalPath,
            SocketListener listener,
            String approvedOrigin,
            SignalRSecurity security,
            ExecutorService ioExecutor,
            ScheduledExecutorService scheduler,
            java.util.function.Consumer<Runnable> onAbortableRegistered,
            java.util.function.Consumer<Runnable> onTerminal) {
        return JakartaUpgrade.upgrade(
                request,
                response,
                canonicalPath,
                listener,
                approvedOrigin,
                security,
                ioExecutor,
                scheduler,
                onAbortableRegistered,
                onTerminal);
    }
}
