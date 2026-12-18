package io.github.izuloom.korda.mcp.server;

import io.github.izuloom.korda.mcp.Identity;
import io.github.izuloom.korda.mcp.McpFailure;
import io.github.izuloom.korda.mcp.Profile;
import io.github.izuloom.korda.mcp.ToolDef;
import io.github.izuloom.korda.mcp.ToolHandler;
import io.github.izuloom.korda.mcp.ToolPolicy;
import io.github.izuloom.korda.mcp.server.internal.Registry;
import io.github.izuloom.korda.mcp.server.internal.ServerChecks;
import io.github.izuloom.korda.mcp.server.internal.stdio.StdioEndpoint;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Clock;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Explicit catalog builder and stdio launcher for one MCP server endpoint lifetime.
 *
 * <p>Construction performs zero I/O and creates an empty copy-on-write catalog with no classpath
 * scanning. Each builder may be consumed at most once by either {@link #serve} or
 * {@link ServletMount#mount}.
 */
public final class McpServerBuilder {
    private final ToolPolicy policy;
    private final Executor executor;
    private final Clock clock;
    private final Registry registry;
    private final AtomicBoolean consumed = new AtomicBoolean();

    /**
     * Creates a new empty copy-on-write catalog bound to host policy, executor, and UTC clock
     * without starting any listener or thread.
     *
     * @param policy host visibility and authorization policy
     * @param executor bounded host worker executor (remains host-owned on shutdown)
     * @param clock UTC clock for expiry, cursor lifetime, and drain deadlines
     * @throws NullPointerException if any argument is null
     */
    public McpServerBuilder(ToolPolicy policy, Executor executor, Clock clock) {
        this.policy = Objects.requireNonNull(policy, "policy");
        this.executor = Objects.requireNonNull(executor, "executor");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.registry = new Registry(policy, executor, clock);
    }

    /**
     * Validates {@code definition} offline, reserves its unique tool name atomically, and binds
     * {@code handler}.
     *
     * @param definition immutable tool definition whose schemas must pass {@code McpValidation}
     * @param handler tool invocation handler
     * @return lease-like {@link Registration} bound to the newly created entry token
     * @throws NullPointerException if {@code definition} or {@code handler} is null
     * @throws IllegalArgumentException if a tool with the same name is already registered
     * @throws McpFailure with {@code BAD_SCHEMA}, {@code LIMIT}, or {@code CLOSED}
     */
    public Registration tool(ToolDef definition, ToolHandler handler) {
        Objects.requireNonNull(definition, "definition");
        Objects.requireNonNull(handler, "handler");
        return registry.registerTool(definition, handler);
    }

    /**
     * Reserves an explicit {@code korda:} resource URI atomically and binds {@code reader}.
     *
     * @param definition validated resource descriptor
     * @param reader host resource reader callback
     * @return lease-like {@link Registration} bound to the newly created entry token
     * @throws NullPointerException if {@code definition} or {@code reader} is null
     * @throws IllegalArgumentException if the URI is already registered
     * @throws McpFailure with {@code LIMIT}, {@code UNAVAILABLE}, or {@code CLOSED}
     */
    public Registration resource(ResourceDef definition, ResourceReader reader) {
        Objects.requireNonNull(definition, "definition");
        Objects.requireNonNull(reader, "reader");
        return registry.registerResource(definition, reader);
    }

    /**
     * Reserves an explicit prompt name atomically and binds {@code provider}.
     *
     * @param definition validated prompt descriptor
     * @param provider host prompt provider callback
     * @return lease-like {@link Registration} bound to the newly created entry token
     * @throws NullPointerException if {@code definition} or {@code provider} is null
     * @throws IllegalArgumentException if the prompt name is already registered
     * @throws McpFailure with {@code LIMIT}, {@code UNAVAILABLE}, or {@code CLOSED}
     */
    public Registration prompt(PromptDef definition, PromptProvider provider) {
        Objects.requireNonNull(definition, "definition");
        Objects.requireNonNull(provider, "provider");
        return registry.registerPrompt(definition, provider);
    }

    /**
     * Consumes this unused builder and the exclusively transferred binary streams to start one
     * authenticated stdio MCP endpoint speaking {@code profile} only.
     *
     * <p>On any setup failure both {@code in} and {@code out} are closed before propagating the
     * failure, leaving no partial server running.
     *
     * @param profile exact protocol profile ({@link Profile#MODERN_20260728} or
     *     {@link Profile#LEGACY_20251125})
     * @param identity fixed host-authenticated identity for this stdio endpoint
     * @param in exclusively transferred protocol input stream
     * @param out exclusively transferred protocol output stream (never used for diagnostics)
     * @return active {@link RunningServer} handle
     * @throws NullPointerException if any argument is null
     * @throws IllegalStateException if this builder was already consumed
     * @throws McpFailure with {@code LIMIT} or {@code UNAVAILABLE} on setup failure
     */
    public RunningServer serve(Profile profile, Identity identity, InputStream in, OutputStream out) {
        Objects.requireNonNull(profile, "profile");
        Objects.requireNonNull(identity, "identity");
        Objects.requireNonNull(in, "in");
        Objects.requireNonNull(out, "out");
        if (!consumed.compareAndSet(false, true)) {
            throw new IllegalStateException("McpServerBuilder has already been consumed");
        }
        String traceId = ServerChecks.randomHex128();
        try {
            registry.configureEndpointMode(profile, false, traceId);
            return StdioEndpoint.start(registry, profile, identity, in, out, executor, clock, traceId);
        } catch (McpFailure failure) {
            closeQuietly(in);
            closeQuietly(out);
            registry.markClosed();
            throw failure;
        } catch (Throwable t) {
            closeQuietly(in);
            closeQuietly(out);
            registry.markClosed();
            throw new McpFailure("UNAVAILABLE", traceId);
        }
    }

    /** Consumes this builder exclusively for {@link ServletMount#mount}, rejecting reuse. */
    void consumeForServletMount() {
        if (!consumed.compareAndSet(false, true)) {
            throw new IllegalStateException("McpServerBuilder has already been consumed");
        }
    }

    /** Returns the internal copy-on-write catalog owned by this builder. */
    Registry registry() {
        return registry;
    }

    /** Returns the borrowed host worker executor. */
    Executor executor() {
        return executor;
    }

    /** Returns the borrowed UTC clock. */
    Clock clock() {
        return clock;
    }

    /** Closes an owned stream silently during failed setup cleanup. */
    private static void closeQuietly(AutoCloseable stream) {
        try {
            stream.close();
        } catch (IOException | RuntimeException ignored) {
            // Suppress close errors to preserve original setup failure.
        } catch (Exception ignored) {
            // Suppress close errors to preserve original setup failure.
        }
    }
}
