package io.github.izuloom.korda.mcp.server;

import io.github.izuloom.korda.mcp.Identity;
import java.net.URI;
import java.util.concurrent.CompletionStage;

/**
 * Host callback reading one explicitly registered plain-text resource for a freshly authorized
 * {@link Identity}.
 *
 * <p>Reads may overlap concurrently and must not depend on thread-local state. Denied or
 * unresolvable targets must never disclose values or existence.
 */
public interface ResourceReader {

    /**
     * Asynchronously reads the registered resource identified by {@code uri} on behalf of
     * {@code identity}.
     *
     * @param identity freshly verified caller identity
     * @param uri exact registered {@code korda:} URI
     * @return completion stage yielding one bounded UTF-8 text value
     */
    CompletionStage<String> read(Identity identity, URI uri);
}
