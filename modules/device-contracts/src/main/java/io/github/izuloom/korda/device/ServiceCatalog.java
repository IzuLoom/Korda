package io.github.izuloom.korda.device;

import java.util.Optional;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

/**
 * Authoritative host SPI for publishing approved endpoint manifests, discovering visible services
 * by paginated snapshots, watching ordered catalog deltas and conditionally withdrawing leases.
 *
 * <p>Implementations enforce live authorization on every page and delta, never reveal filtered
 * counts, and terminate invalid, expired or overflowing watches with {@code RESYNC_REQUIRED}.
 */
public interface ServiceCatalog {
    /**
     * Publishes an approved {@link Manifest} for the active owner lease, suppressing exact
     * duplicates while rejecting stale leases or unauthorized capabilities.
     *
     * @param owner verified endpoint owner principal
     * @param lease active ownership lease
     * @param approved approved manifest snapshot
     * @return stage completing with {@code null} once published, or failing with
     *     {@link DeviceException}
     */
    CompletionStage<Void> publish(Principal owner, Lease lease, Manifest approved);

    /**
     * Discovers a sorted page of 0..{@code limit} authorized manifests offering {@code service}.
     *
     * <p>The initial call passes {@link Optional#empty()} for {@code after}; intermediate pages
     * return {@code next} and the terminal page returns {@code watchCursor}.
     *
     * @param caller verified discovering principal
     * @param service dotted service name matching {@code [A-Za-z0-9._-]{1,128}}
     * @param after optional pagination cursor from the previous page
     * @param limit inclusive page size in {@code 1..100}
     * @return stage resolving to an immutable {@link CatalogPage} or failing with
     *     {@link DeviceException}
     */
    CompletionStage<CatalogPage> discover(
            Principal caller, String service, Optional<String> after, int limit);

    /**
     * Subscribes to ordered visible {@link CatalogChange} events starting strictly after the
     * snapshot cut identified by a terminal page's {@code watchCursor}.
     *
     * <p>Requires positive demand, rejects page cursors, and terminates with
     * {@link DeviceException} carrying {@code RESYNC_REQUIRED} on stale authority, invalid/expired
     * cursor or queue overflow.
     *
     * @param caller verified watching principal
     * @param cursor opaque terminal {@code watchCursor} from {@link #discover}
     * @return non-null reactive publisher of visible catalog transitions
     */
    Flow.Publisher<CatalogChange> watch(Principal caller, String cursor);

    /**
     * Conditionally withdraws the published manifest only if {@code observed} matches the currently
     * active lease publication, ensuring a delayed disconnect cannot hide a replacement lease.
     *
     * @param tenant tenant identifier matching {@code [A-Za-z0-9_-]{1,128}}
     * @param observed lease snapshot requesting withdrawal
     * @return stage resolving to {@code true} if the current publication was withdrawn, else
     *     {@code false}
     */
    CompletionStage<Boolean> withdraw(String tenant, Lease observed);
}
