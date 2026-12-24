package org.folio.services.migration.async;

import static org.apache.logging.log4j.LogManager.getLogger;

import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.pgclient.PgException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;
import org.apache.logging.log4j.Logger;

/**
 * Helpers for migration services that process every record in its own transaction.
 */
public final class MigrationProcessing {

  static final String DEADLOCK_SQL_STATE = "40P01";
  static final String SERIALIZATION_FAILURE_SQL_STATE = "40001";
  static final int MAX_RETRIES = 2;
  static final long RETRY_PAUSE_MS = 1000;

  private static final Logger log = getLogger(MigrationProcessing.class);

  private MigrationProcessing() {
  }

  /**
   * Processes every id with the processor, at most {@code concurrency} ids at the same time,
   * and waits for all of them. A failed id does not stop the others.
   */
  public static Future<MigrationBatchResult> processEach(Collection<String> ids, int concurrency,
                                                         Function<String, Future<Void>> processor) {
    var queue = List.copyOf(ids);
    var next = new AtomicInteger();
    var processed = new AtomicInteger();
    var failures = new ConcurrentHashMap<String, Throwable>();
    if (queue.isEmpty()) {
      return Future.succeededFuture(new MigrationBatchResult(0, Map.of()));
    }
    var workers = new ArrayList<Future<Void>>();
    var workerCount = Math.clamp(concurrency, 1, queue.size());
    for (int i = 0; i < workerCount; i++) {
      workers.add(worker(queue, next, processed, failures, processor));
    }
    return Future.join(workers)
      .transform(notUsed -> Future.succeededFuture(new MigrationBatchResult(processed.get(), Map.copyOf(failures))));
  }

  /**
   * Runs the action and retries it on deadlock (40P01) and serialization failure (40001),
   * up to {@link #MAX_RETRIES} times with a pause of {@link #RETRY_PAUSE_MS}.
   */
  public static <T> Future<T> withRetry(Vertx vertx, String description, Supplier<Future<T>> action) {
    return withRetry(vertx, description, action, 0);
  }

  private static <T> Future<T> withRetry(Vertx vertx, String description, Supplier<Future<T>> action, int attempt) {
    return action.get()
      .recover(error -> {
        if (attempt >= MAX_RETRIES || !isRetryable(error)) {
          return Future.failedFuture(error);
        }
        log.warn("withRetry:: Retrying {} after attempt {} due to: {}", description, attempt + 1, error.getMessage());
        Promise<T> promise = Promise.promise();
        vertx.setTimer(RETRY_PAUSE_MS, timerId ->
          withRetry(vertx, description, action, attempt + 1).onComplete(promise));
        return promise.future();
      });
  }

  static boolean isRetryable(Throwable error) {
    for (Throwable t = error; t != null; t = t.getCause()) {
      if (t instanceof PgException pgException) {
        var state = pgException.getSqlState();
        return DEADLOCK_SQL_STATE.equals(state) || SERIALIZATION_FAILURE_SQL_STATE.equals(state);
      }
    }
    return false;
  }

  private static Future<Void> worker(List<String> queue, AtomicInteger next, AtomicInteger processed,
                                     Map<String, Throwable> failures, Function<String, Future<Void>> processor) {
    var index = next.getAndIncrement();
    if (index >= queue.size()) {
      return Future.succeededFuture();
    }
    var id = queue.get(index);
    Future<Void> result;
    try {
      result = processor.apply(id);
    } catch (Exception e) {
      result = Future.failedFuture(e);
    }
    return result
      .transform(ar -> {
        if (ar.succeeded()) {
          processed.incrementAndGet();
        } else {
          failures.put(id, ar.cause());
        }
        return worker(queue, next, processed, failures, processor);
      });
  }
}
