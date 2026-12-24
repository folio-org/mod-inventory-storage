package org.folio.services.migration.async;

import static org.folio.services.migration.async.AbstractAsyncMigrationJobRunner.ASYNC_MIGRATION_JOB_ID_HEADER;
import static org.folio.services.migration.async.AbstractAsyncMigrationJobRunner.ASYNC_MIGRATION_JOB_NAME;
import static org.folio.services.migration.async.StatisticalCodesMigrationConfig.HOLDINGS_STATISTICAL_CODES_CONFIG;
import static org.folio.services.migration.async.StatisticalCodesMigrationConfig.INSTANCE_STATISTICAL_CODES_CONFIG;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.apache.commons.collections4.map.CaseInsensitiveMap;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.folio.rest.jaxrs.model.AsyncMigrationJob;
import org.folio.rest.jaxrs.model.AsyncMigrationJob.JobStatus;
import org.folio.services.migration.MigrationName;

/**
 * Processes the async migration messages of one poll. Every message carries one record id;
 * the job id and the migration name are taken from the message headers, the job status from the database.
 * Messages of jobs in {@link AsyncMigrationJobService#PROCESSED_STATUSES} are processed, including "Completed" jobs
 * that got their status before their last messages were processed; the others are dropped.
 */
public final class AsyncMigrationRecordProcessor {

  private static final String TENANT_HEADER = "x-okapi-tenant";
  private static final Logger log = LogManager.getLogger(AsyncMigrationRecordProcessor.class);

  private final Context vertxContext;
  private final AsyncMigrationSettings settings;
  private final Cache<JobKey, JobStatus> jobStatusCache;

  public AsyncMigrationRecordProcessor(Context vertxContext, AsyncMigrationSettings settings) {
    this.vertxContext = vertxContext;
    this.settings = settings;
    this.jobStatusCache = Caffeine.newBuilder()
      .expireAfterWrite(Duration.ofSeconds(settings.jobStatusCacheSeconds()))
      .maximumSize(1000)
      .build();
  }

  /**
   * Processes the records one group (tenant, job, migration) after another. The future fails only on an
   * unexpected error (e.g. the database is not available); failures of single records are counted in the job.
   */
  public Future<Void> processRecords(Iterable<ConsumerRecord<String, JsonObject>> records) {
    var groups = groupRecords(records);
    Future<Void> result = Future.succeededFuture();
    for (var group : groups.entrySet()) {
      result = result.compose(notUsed -> processGroup(group.getKey(), group.getValue()));
    }
    return result;
  }

  static Map<JobKey, Set<String>> groupRecords(Iterable<ConsumerRecord<String, JsonObject>> records) {
    var result = new LinkedHashMap<JobKey, Set<String>>();
    for (var consumerRecord : records) {
      var tenantId = header(consumerRecord, TENANT_HEADER);
      var jobId = header(consumerRecord, ASYNC_MIGRATION_JOB_ID_HEADER);
      var migrationName = header(consumerRecord, ASYNC_MIGRATION_JOB_NAME);
      if (tenantId.isEmpty() || jobId.isEmpty() || migrationName.isEmpty() || consumerRecord.key() == null) {
        var offset = consumerRecord.offset();
        log.warn("groupRecords:: Skipping a message without tenant, job id, migration name or key [offset={}]",
          offset);
        continue;
      }
      result.computeIfAbsent(new JobKey(tenantId.get(), jobId.get(), migrationName.get()),
        k -> new LinkedHashSet<>()).add(consumerRecord.key());
    }
    return result;
  }

  private Future<Void> processGroup(JobKey key, Set<String> ids) {
    var count = ids.size();
    return getJobStatus(key)
      .compose(status -> {
        if (!shouldProcess(status)) {
          log.debug("processGroup:: Dropping {} messages of a cancelled or failed job [{}, status={}]",
            count, key, status);
          return Future.succeededFuture();
        }
        var headers = headers(key.tenantId());
        var service = migrationService(key.migrationName(), headers);
        if (service == null) {
          log.warn("processGroup:: Unknown migration, dropping {} messages [{}]", count, key);
          return Future.succeededFuture();
        }
        return service.runMigrationForIds(ids)
          .compose(result -> logResult(key, headers, result));
      });
  }

  /**
   * Returns true for the statuses of {@link AsyncMigrationJobService#PROCESSED_STATUSES}; a missing job
   * is treated as cancelled.
   */
  static boolean shouldProcess(JobStatus status) {
    return status != null && AsyncMigrationJobService.PROCESSED_STATUSES.contains(status);
  }

  private Future<Void> logResult(JobKey key, Map<String, String> headers, MigrationBatchResult result) {
    result.failures().forEach((id, error) ->
      log.error("logResult:: Unable to migrate record [recordId={}, {}]", id, key, error));
    return new AsyncMigrationJobService(vertxContext, headers)
      .logJobProcessed(key.migrationName(), key.jobId(), result.processed(), result.failed())
      .onSuccess(job -> jobStatusCache.put(key.withoutMigration(), job.getJobStatus()))
      .mapEmpty();
  }

  private Future<JobStatus> getJobStatus(JobKey key) {
    var cacheKey = key.withoutMigration();
    var cached = jobStatusCache.getIfPresent(cacheKey);
    if (cached != null) {
      return Future.succeededFuture(cached);
    }
    return new AsyncMigrationJobService(vertxContext, headers(key.tenantId()))
      .getAsyncJob(key.jobId())
      .map(job -> {
        var status = Optional.ofNullable(job).map(AsyncMigrationJob::getJobStatus).orElse(JobStatus.CANCELLED);
        jobStatusCache.put(cacheKey, status);
        return status;
      });
  }

  private AsyncBaseMigrationService migrationService(String migrationName, Map<String, String> headers) {
    var concurrency = settings.consumerConcurrency();
    if (MigrationName.ITEM_SHELVING_ORDER_MIGRATION.getValue().equals(migrationName)) {
      return new ShelvingOrderAsyncMigrationService(vertxContext, headers);
    }
    if (MigrationName.ITEM_DATA_MIGRATION.getValue().equals(migrationName)) {
      return new ItemDataMigrationService(vertxContext, headers, concurrency);
    }
    for (var config : List.of(INSTANCE_STATISTICAL_CODES_CONFIG, HOLDINGS_STATISTICAL_CODES_CONFIG)) {
      if (config.migrationName().equals(migrationName)) {
        return new StatisticalCodesMigrationService(config, vertxContext, headers, concurrency);
      }
    }
    return null;
  }

  private static Map<String, String> headers(String tenantId) {
    var headers = new CaseInsensitiveMap<String, String>();
    headers.put(TENANT_HEADER, tenantId);
    return headers;
  }

  private static Optional<String> header(ConsumerRecord<String, JsonObject> consumerRecord, String name) {
    var header = consumerRecord.headers().lastHeader(name);
    if (header == null || header.value() == null) {
      return Optional.empty();
    }
    return Optional.of(new String(header.value(), StandardCharsets.UTF_8));
  }

  record JobKey(String tenantId, String jobId, String migrationName) {
    JobKey withoutMigration() {
      return new JobKey(tenantId, jobId, null);
    }

    @Override
    public String toString() {
      return "tenant=" + tenantId + ", jobId=" + jobId + ", migration=" + migrationName;
    }
  }
}
