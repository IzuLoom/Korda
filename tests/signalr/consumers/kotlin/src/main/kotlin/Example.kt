import io.github.izuloom.korda.signalr.*
import java.util.concurrent.CompletableFuture

fun chatExample(access: HubAccess): HubEndpoint {
    val text = HubCodecs.text()
    return HubEndpoint.builder("/chat", access)
        .method("Echo", { a -> a.next(text) }, text,
            { _, s -> CompletableFuture.completedFuture(s) })
        .stream("Mirror", { a -> a.upload(text) }, text, { _, input -> input })
        .build()
}
