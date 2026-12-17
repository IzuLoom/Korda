package io.github.izuloom.korda.device;

import java.util.concurrent.CompletionStage;

/**
 * Host SPI reserving immutable out-of-band HTTPS transfer metadata for an authorized
 * {@link TransferOffer}.
 *
 * <p>Implementations return exactly {@code 4194304} (4 MiB) as the Wire v1 part size, never return
 * a redirect or transfer content, reject changed offers with {@code IDEMPOTENCY_CONFLICT}, and
 * surface {@code UNSUPPORTED} only for an authorized caller when transfers are disabled.
 */
public interface TransferBroker {
    /**
     * Validates and reserves immutable transfer metadata for {@code offer} under the active
     * presenting lease and verified principal.
     *
     * @param caller verified connector principal
     * @param delivery active lease of the presenting connection
     * @param offer immutable transfer metadata offer
     * @return stage resolving to the agreed positive Wire v1 part size ({@code 4194304}) or
     *     failing with {@link DeviceException}
     */
    CompletionStage<Long> ready(Principal caller, Lease delivery, TransferOffer offer);
}
