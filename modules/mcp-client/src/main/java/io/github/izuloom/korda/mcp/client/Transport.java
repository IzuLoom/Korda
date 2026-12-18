package io.github.izuloom.korda.mcp.client;

/**
 * Closed set of caller-selected MCP transport targets.
 *
 * <p>Each connection binds explicitly to either {@link HttpTarget} or {@link ChildTarget} with no
 * automatic fallback between transport kinds or protocol profiles.
 */
public sealed interface Transport permits HttpTarget, ChildTarget {}
