package org.folio.services.migration.async;

import static org.folio.InventoryKafkaTopic.ASYNC_MIGRATION;

import io.vertx.core.AbstractVerticle;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.json.JsonObject;
import io.vertx.kafka.client.common.TopicPartition;
import io.vertx.kafka.client.consumer.KafkaConsumer;
import io.vertx.kafka.client.consumer.KafkaConsumerRecords;
import io.vertx.kafka.client.serialization.JsonObjectDeserializer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.folio.kafka.KafkaConfig;
import org.folio.kafka.services.KafkaEnvironmentProperties;

/**
 * Consumes the async migration topics of all tenants. The next poll starts only after the records of the previous
 * poll are processed and committed, so a committed offset always means processed records. If processing fails
 * with an unexpected error, the consumer seeks back to the first record of the poll and retries after a pause.
 */
public class AsyncMigrationConsumerVerticle extends AbstractVerticle {
  private static final Logger log = LogManager.getLogger(AsyncMigrationConsumerVerticle.class);
  private static final String TENANT_FOR_MIGRATION = "\\w{1,}";
  private static final long EMPTY_POLL_PAUSE_MS = 1000L;
  private static final long ERROR_PAUSE_MS = 5000L;
  private static final Duration POLL_TIMEOUT = Duration.ofMillis(100);

  private KafkaConsumer<String, JsonObject> consumer;
  private AsyncMigrationRecordProcessor processor;
  private volatile boolean stopped;

  public static Map<String, String> getKafkaConsumerProperties(String groupId) {
    var kafkaConfig = KafkaConfig.builder()
      .envId(KafkaEnvironmentProperties.environment())
      .kafkaHost(KafkaEnvironmentProperties.host())
      .kafkaPort(KafkaEnvironmentProperties.port())
      .consumerValueDeserializerClass(JsonObjectDeserializer.class.getName())
      .build();
    var consumerProps = kafkaConfig.getConsumerProps();
    consumerProps.put(ConsumerConfig.GROUP_ID_CONFIG, groupId);
    consumerProps.put(ConsumerConfig.METADATA_MAX_AGE_CONFIG, "15000");
    consumerProps.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
    return consumerProps;
  }

  @Override
  public void start(Promise<Void> startPromise) {
    log.info("start:: Starting AsyncMigrationConsumerVerticle");
    var topicName = ASYNC_MIGRATION.fullTopicName(TENANT_FOR_MIGRATION);
    var settings = AsyncMigrationSettings.fromEnvironment();
    processor = new AsyncMigrationRecordProcessor(context, settings);
    consumer = KafkaConsumer
      .create(vertx, getKafkaConsumerProperties(AsyncMigrationConsumerVerticle.class.getSimpleName() + "_group"));

    consumer.subscribe(Pattern.compile(topicName))
      .onSuccess(event -> {
        log.info("Consumer created. SubscriptionPattern: {}, settings: {}", topicName, settings);
        startPromise.complete();
        scheduleNextPoll(0);
      })
      .onFailure(startPromise::fail);
  }

  @Override
  public void stop(Promise<Void> stopPromise) {
    stopped = true;
    if (consumer == null) {
      stopPromise.complete();
      return;
    }
    consumer.close().onComplete(ar -> stopPromise.complete());
  }

  private void scheduleNextPoll(long delayMs) {
    if (stopped) {
      return;
    }
    if (delayMs <= 0) {
      context.runOnContext(v -> pollOnce());
    } else {
      vertx.setTimer(delayMs, v -> pollOnce());
    }
  }

  private void pollOnce() {
    if (stopped) {
      return;
    }
    consumer.poll(POLL_TIMEOUT)
      .compose(records -> records.isEmpty()
                          ? Future.succeededFuture(EMPTY_POLL_PAUSE_MS)
                          : processAndCommit(records))
      .onSuccess(this::scheduleNextPoll)
      .onFailure(error -> {
        log.error("pollOnce:: Unable to poll async migration messages", error);
        scheduleNextPoll(ERROR_PAUSE_MS);
      });
  }

  private Future<Long> processAndCommit(KafkaConsumerRecords<String, JsonObject> records) {
    var firstOffsets = firstOffsets(records);
    return processor.processRecords(records.records())
      .compose(notUsed -> consumer.commit())
      .map(0L)
      .recover(error -> {
        var count = records.size();
        log.error("processAndCommit:: Unable to process {} async migration messages, they will be consumed again",
          count, error);
        return seekBack(firstOffsets).map(ERROR_PAUSE_MS);
      });
  }

  private Future<Void> seekBack(Map<TopicPartition, Long> offsets) {
    var seeks = new ArrayList<Future<Void>>();
    offsets.forEach((partition, offset) -> seeks.add(consumer.seek(partition, offset)));
    return Future.join(seeks).mapEmpty();
  }

  private static Map<TopicPartition, Long> firstOffsets(KafkaConsumerRecords<String, JsonObject> records) {
    var result = new HashMap<TopicPartition, Long>();
    for (ConsumerRecord<String, JsonObject> rec : records.records()) {
      result.merge(new TopicPartition(rec.topic(), rec.partition()), rec.offset(), Math::min);
    }
    return result;
  }
}
