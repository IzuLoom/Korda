package io.github.izuloom.korda.signalr.internal.binding;

import io.github.izuloom.korda.signalr.Arguments;
import io.github.izuloom.korda.signalr.HubArguments;
import io.github.izuloom.korda.signalr.HubCodec;
import io.github.izuloom.korda.signalr.HubValue;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Flow;

/**
 * Invocation-local single-pass cursor maintaining independent ordinary argument and upload stream indices,
 * gating provisional upload publishers until full decode succeeds, and closing in {@code finally}.
 */
public final class ArgumentCursor implements HubArguments {

    /**
     * Result of a successful synchronous {@link #bind(Arguments)} pass containing decoded arguments and active uploads.
     *
     * @param <A> decoded arguments type
     * @param arguments non-null decoded arguments object
     * @param uploads immutable list of activated upload publishers in binding order
     */
    public record BindResult<A>(A arguments, List<BoundedUploadPublisher<?>> uploads) {

        /**
         * Validates non-null components and copies the upload list into an immutable snapshot.
         */
        public BindResult {
            Objects.requireNonNull(arguments, "arguments");
            uploads = List.copyOf(Objects.requireNonNull(uploads, "uploads"));
        }
    }

    private final List<HubValue> ordinaryArguments;
    private final List<String> uploadStreamIds;
    private final UploadStreamFactory uploadFactory;
    private final List<BoundedUploadPublisher<?>> provisionalUploads = new ArrayList<>();
    private int ordinaryIndex;
    private int uploadIndex;
    private boolean closed;

    /**
     * Constructs a cursor over ordered ordinary wire values and upload stream identifiers.
     *
     * @param ordinaryArguments non-null list of non-null ordinary wire argument values
     * @param uploadStreamIds non-null list of non-null upload stream identifiers
     * @param uploadFactory non-null factory creating provisional upload publishers
     */
    public ArgumentCursor(
            List<HubValue> ordinaryArguments,
            List<String> uploadStreamIds,
            UploadStreamFactory uploadFactory) {
        this.ordinaryArguments = List.copyOf(Objects.requireNonNull(ordinaryArguments, "ordinaryArguments"));
        this.uploadStreamIds = List.copyOf(Objects.requireNonNull(uploadStreamIds, "uploadStreamIds"));
        this.uploadFactory = Objects.requireNonNull(uploadFactory, "uploadFactory");
    }

    /**
     * Executes {@code binder} against this cursor, verifies exact exhaustion of both argument spaces and a non-null
     * return value, activates provisional uploads on success, disposes them on failure, and closes this cursor.
     *
     * @param <A> decoded arguments type
     * @param binder non-null explicit argument decoder
     * @return bound arguments and activated upload publishers
     */
    public <A> BindResult<A> bind(Arguments<A> binder) {
        Objects.requireNonNull(binder, "binder");
        if (closed) {
            throw new IllegalStateException("HubArguments cursor is already closed");
        }
        boolean succeeded = false;
        try {
            A decoded = binder.decode(this);
            if (decoded == null) {
                throw new IllegalArgumentException("Arguments.decode returned null");
            }
            if (ordinaryIndex != ordinaryArguments.size()) {
                throw new IllegalArgumentException("Unconsumed ordinary hub arguments");
            }
            if (uploadIndex != uploadStreamIds.size()) {
                throw new IllegalArgumentException("Unconsumed upload stream arguments");
            }
            for (BoundedUploadPublisher<?> upload : provisionalUploads) {
                upload.activate();
            }
            succeeded = true;
            return new BindResult<>(decoded, List.copyOf(provisionalUploads));
        } finally {
            closed = true;
            if (!succeeded) {
                for (BoundedUploadPublisher<?> upload : provisionalUploads) {
                    upload.disposeProvisional();
                }
            }
        }
    }

    /**
     * Consumes and decodes the next ordinary positional wire argument.
     *
     * @param <T> decoded argument type
     * @param codec non-null argument codec
     * @return decoded non-null argument value
     */
    @Override
    public <T> T next(HubCodec<T> codec) {
        if (closed) {
            throw new IllegalStateException("HubArguments cursor is closed");
        }
        Objects.requireNonNull(codec, "codec");
        if (ordinaryIndex >= ordinaryArguments.size()) {
            throw new IllegalArgumentException("Missing ordinary hub argument");
        }
        HubValue raw = ordinaryArguments.get(ordinaryIndex++);
        T decoded = codec.decode(raw);
        if (decoded == null) {
            throw new IllegalArgumentException("Argument codec returned null");
        }
        return decoded;
    }

    /**
     * Consumes the next upload stream identifier and returns a provisionally gated publisher.
     *
     * @param <T> decoded stream item type
     * @param codec non-null stream item codec
     * @return provisionally gated upload publisher
     */
    @Override
    public <T> Flow.Publisher<T> upload(HubCodec<T> codec) {
        if (closed) {
            throw new IllegalStateException("HubArguments cursor is closed");
        }
        Objects.requireNonNull(codec, "codec");
        if (uploadIndex >= uploadStreamIds.size()) {
            throw new IllegalArgumentException("Missing upload stream argument");
        }
        String streamId = uploadStreamIds.get(uploadIndex++);
        BoundedUploadPublisher<T> publisher = Objects.requireNonNull(
                uploadFactory.create(streamId, codec), "uploadFactory returned null");
        provisionalUploads.add(publisher);
        return publisher;
    }

    /**
     * Permanently closes this cursor so any subsequent retained access throws {@link IllegalStateException}.
     */
    public void close() {
        closed = true;
    }
}
