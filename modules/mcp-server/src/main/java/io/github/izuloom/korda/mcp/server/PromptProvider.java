package io.github.izuloom.korda.mcp.server;

import io.github.izuloom.korda.mcp.Identity;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionStage;

/**
 * Host callback producing an immutable ordered list of {@link Message} values for an authorized
 * prompt invocation with its exact declared arguments.
 *
 * <p>Implementations must not trigger implicit tool actions, URL navigation, or ambient credential
 * lookups, and must refuse stale scopes before disclosure.
 */
public interface PromptProvider {

    /**
     * Asynchronously produces ordered prompt messages for {@code identity} using the frozen exact
     * argument map {@code arguments}.
     *
     * @param identity freshly verified caller identity
     * @param arguments unmodifiable map matching the prompt's exact declared required argument names
     * @return completion stage yielding at most 64 messages fitting within the 256 KiB aggregate cap
     */
    CompletionStage<List<Message>> get(Identity identity, Map<String, String> arguments);
}
