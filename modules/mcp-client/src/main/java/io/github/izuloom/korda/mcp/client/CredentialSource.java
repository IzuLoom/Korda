package io.github.izuloom.korda.mcp.client;

import io.github.izuloom.korda.mcp.Identity;
import java.net.URI;
import java.util.concurrent.CompletionStage;

/**
 * Host-owned outbound credential resolver supplying short-lived bearer tokens scoped to an
 * authenticated identity and exact HTTPS resource URI.
 *
 * <p>Returned tokens must omit any {@code Bearer } prefix and contain no whitespace or control
 * characters. Tokens are never persisted, logged, shared across identities, or replayed on
 * mutating requests.
 */
public interface CredentialSource {

    /**
     * Asynchronously resolves a short-lived opaque bearer token for {@code identity} targeting
     * {@code resource} via the local {@code credentialRef}.
     *
     * @param identity authenticated caller identity for the current security partition
     * @param resource exact approved HTTPS resource URI
     * @param credentialRef opaque local lookup reference from {@link HttpTarget}
     * @return completion stage yielding the raw bearer token value without prefix, or failing
     *     exceptionally when authorization is unavailable or denied
     */
    CompletionStage<String> bearer(Identity identity, URI resource, String credentialRef);
}
