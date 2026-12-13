package io.github.izuloom.korda.mxc.internal.spi;

import io.github.izuloom.korda.mxc.CancellationDisposition;
import io.github.izuloom.korda.mxc.CleanupReport;
import io.github.izuloom.korda.mxc.MxcOperation;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/** Maps a copied result while preserving its owning operation and cleanup. */
public final class MappedOperation<T, R> implements MxcOperation<R> {
  private final MxcOperation<T> source;
  private final Function<T, R> mapper;
  private final CompletionStage<R> completion;

  /** Observes a source operation and maps its successful result while forwarding failures. */
  public MappedOperation(MxcOperation<T> source, Function<T, R> mapper) {
    this.source = Objects.requireNonNull(source);
    this.mapper = Objects.requireNonNull(mapper);
    CompletableFuture<R> observer = new CompletableFuture<>();
    source
        .completion()
        .whenComplete((value, failure) -> {
          if (failure != null) observer.completeExceptionally(failure);
          else {
            try {
              observer.complete(mapper.apply(value));
            } catch (Throwable mappingFailure) {
              observer.completeExceptionally(mappingFailure);
            }
          }
        });
    this.completion = observer.minimalCompletionStage();
  }

  /** Returns the completion view with the source success value mapped to the public result. */
  @Override
  public CompletionStage<R> completion() {
    return completion;
  }

  /** Forwards cancellation to the source operation. */
  @Override
  public CancellationDisposition cancel() {
    return source.cancel();
  }

  /** Waits for the source result and maps it on the calling thread. */
  @Override
  public R await() throws InterruptedException {
    return mapper.apply(source.await());
  }

  /** Waits up to the supplied observation budget for the source result and maps it on the caller. */
  @Override
  public R await(Duration timeout) throws InterruptedException, TimeoutException {
    return mapper.apply(source.await(timeout));
  }

  /** Returns the source operation's native cleanup observation. */
  @Override
  public CompletionStage<CleanupReport> cleanup() {
    return source.cleanup();
  }
}
