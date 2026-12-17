package org.folio.services.domainevent;

import static org.apache.logging.log4j.LogManager.getLogger;

import io.vertx.core.AsyncResult;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.streams.ReadStream;
import io.vertx.kafka.client.producer.KafkaProducer;
import io.vertx.kafka.client.producer.KafkaProducerRecord;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.LongFunction;
import org.apache.logging.log4j.Logger;

/**
 * Publishes every record of a stream and counts only the records acknowledged by Kafka.
 * The future completes after the stream has ended and every send is acknowledged. It fails on the first
 * failed send, on a stream error, or when the progress handler fails. The progress handler receives the number
 * of acknowledged records.
 */
final class AcknowledgedStreamPublisher<R> {

  private static final Logger log = getLogger(AcknowledgedStreamPublisher.class);

  private final ReadStream<R> readStream;
  private final KafkaProducer<String, String> producer;
  private final Function<R, KafkaProducerRecord<String, String>> mapper;
  private final LongFunction<Future<?>> progressHandler;
  private final Promise<Long> promise = Promise.promise();
  // send callbacks may run on another context than the stream handlers
  private final AtomicLong acknowledged = new AtomicLong();
  private final AtomicLong inFlight = new AtomicLong();
  private final AtomicBoolean ended = new AtomicBoolean();

  AcknowledgedStreamPublisher(ReadStream<R> readStream, KafkaProducer<String, String> producer,
                              Function<R, KafkaProducerRecord<String, String>> mapper,
                              LongFunction<Future<?>> progressHandler) {
    this.readStream = readStream;
    this.producer = producer;
    this.mapper = mapper;
    this.progressHandler = progressHandler;
  }

  Future<Long> publish() {
    readStream.exceptionHandler(error -> {
      log.error("publish:: Unable to read the stream", error);
      promise.tryFail(error);
    });
    readStream.endHandler(notUsed -> {
      ended.set(true);
      completeIfDone();
    });
    readStream.handler(this::send);
    return promise.future()
      .onSuccess(records -> log.info("publish:: Total records acknowledged {}", records));
  }

  private void send(R rec) {
    if (promise.future().isComplete()) {
      return;
    }
    var producerRecord = mapper.apply(rec);
    inFlight.incrementAndGet();
    producer.send(producerRecord).onComplete(ar -> onSent(producerRecord, ar));
    if (producer.writeQueueFull()) {
      readStream.pause();
      producer.drainHandler(notUsed -> readStream.resume());
    }
  }

  private void onSent(KafkaProducerRecord<String, String> producerRecord, AsyncResult<?> ar) {
    inFlight.decrementAndGet();
    if (ar.failed()) {
      var key = producerRecord.key();
      var cause = ar.cause();
      log.error("onSent:: Unable to send event [{}]", key, cause);
      stop(cause);
      return;
    }
    progressHandler.apply(acknowledged.incrementAndGet())
      .onFailure(error -> {
        log.warn("onSent:: Publishing stopped by the progress handler: {}", error.getMessage());
        stop(error);
      });
    completeIfDone();
  }

  private void stop(Throwable error) {
    readStream.pause();
    promise.tryFail(error);
  }

  private void completeIfDone() {
    if (ended.get() && inFlight.get() == 0) {
      promise.tryComplete(acknowledged.get());
    }
  }
}
