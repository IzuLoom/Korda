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

  @Override
  public CompletionStage<R> completion() {
    return completion;
  }

  @Override
  public CancellationDisposition cancel() {
    return source.cancel();
  }

  @Override
  public R await() throws InterruptedException {
    return mapper.apply(source.await());
  }

  @Override
  public R await(Duration timeout) throws InterruptedException, TimeoutException {
    return mapper.apply(source.await(timeout));
  }

  @Override
  public CompletionStage<CleanupReport> cleanup() {
    return source.cleanup();
  }
}
