package org.folio.services.migration.async;

import static org.folio.InventoryKafkaTopic.ASYNC_MIGRATION;
import static org.folio.rest.tools.utils.TenantTool.tenantId;
import static org.folio.services.domainevent.DomainEvent.asyncMigrationEvent;

import io.vertx.core.Future;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowStream;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.folio.kafka.services.KafkaProducerRecordBuilder;
import org.folio.rest.jaxrs.model.AsyncMigrationJob;
import org.folio.rest.persist.Conn;
import org.folio.rest.tools.utils.TenantTool;
import org.folio.services.domainevent.CommonDomainEventPublisher;
import org.folio.utils.DatabaseUtils;

/**
 * Publishes one Kafka message per record id of a migration.
 * The count query and the cursor run in one REPEATABLE READ transaction, so the number of records to process
 * ({@code total}) and the published ids come from the same snapshot. The transaction holds an advisory lock
 * of the migration, which shows that the publisher is alive.
 */
public abstract class AbstractAsyncMigrationJobRunner implements AsyncMigrationJobRunner {

  public static final String ASYNC_MIGRATION_JOB_ID_HEADER = "async-migration-job-id";
  public static final String ASYNC_MIGRATION_JOB_NAME = "async-migration-job-name";
  private static final String REPEATABLE_READ_SQL = "SET TRANSACTION ISOLATION LEVEL REPEATABLE READ";
  // a bitmap scan over many rows becomes lossy with the default work_mem and re-reads (and detoasts) rows
  private static final String WORK_MEM_SQL = "SET LOCAL work_mem = '64MB'";
  private final Logger log = LogManager.getLogger(getClass());

  @Override
  public void startAsyncMigration(AsyncMigrationJob migrationJob, AsyncMigrationContext context) {
    context.getVertxContext().runOnContext(notUsed -> startMigration(migrationJob, context));
  }

  /**
   * Counts and publishes the records. Completes with the number of records acknowledged by Kafka.
   */
  protected Future<Long> startMigration(AsyncMigrationJob migrationJob, AsyncMigrationContext context) {
    var jobService = new AsyncMigrationJobService(context.getVertxContext(), context.getOkapiHeaders());
    var publisher = createPublisher(context);
    var postgresClient = context.getPostgresClient();
    var schemaName = postgresClient.getSchemaName();
    var migrationName = context.getMigrationName();
    var jobId = migrationJob.getId();

    return postgresClient.withTrans(conn -> lockAndCount(conn, schemaName, migrationName)
        .compose(total -> jobService.logTotal(migrationName, total, jobId))
        .compose(notUsed -> openStream(schemaName, conn))
        .compose(stream -> publisher.publishStreamAcknowledged(stream,
            row -> rowToProducerRecord(row, migrationJob, context),
            published -> jobService.logJobDetails(migrationName, migrationJob, published))
          .eventually(stream::close)))
      .onSuccess(published -> {
        log.info("startMigration:: All ids have been published [migration={}, jobId={}, published={}]",
          migrationName, jobId, published);
        jobService.logPublishingCompleted(migrationName, published, jobId);
      })
      .onFailure(error -> {
        log.warn("startMigration:: Unable to publish ids [migration={}, jobId={}]", migrationName, jobId, error);
        jobService.logJobFail(jobId);
      });
  }

  private static CommonDomainEventPublisher<AsyncMigrationJob> createPublisher(AsyncMigrationContext context) {
    return new CommonDomainEventPublisher<>(context.getVertxContext(), context.getOkapiHeaders(),
      ASYNC_MIGRATION.fullTopicName(tenantId(context.getOkapiHeaders())));
  }

  /**
   * Switches the transaction to REPEATABLE READ with a larger work_mem, takes the publishing lock of the migration
   * and counts the records.
   */
  private Future<Long> lockAndCount(Conn conn, String schemaName, String migrationName) {
    return conn.execute(REPEATABLE_READ_SQL)
      .compose(notUsed -> conn.execute(WORK_MEM_SQL))
      .compose(notUsed -> AsyncMigrationLocks.tryLock(conn,
        AsyncMigrationLocks.publishingKey(schemaName, migrationName)))
      .compose(locked -> Boolean.TRUE.equals(locked)
                         ? conn.execute(countSql(schemaName))
                         : Future.failedFuture(new IllegalStateException(
                           "Another publishing of the migration is in progress [migration=" + migrationName + "]")))
      .map(rows -> rows.iterator().next().getLong(0))
      .onSuccess(total -> log.info("lockAndCount:: Records to publish [migration={}, total={}]",
        migrationName, total));
  }

  /**
   * SELECT of the record ids to publish, the id column must be named {@code id}.
   */
  protected abstract String selectSql(String schemaName);

  /**
   * Counts the records returned by {@link #selectSql(String)}.
   */
  protected abstract String countSql(String schemaName);

  protected Future<RowStream<Row>> openStream(String schemaName, Conn connection) {
    return DatabaseUtils.selectStream(connection, selectSql(schemaName));
  }

  private KafkaProducerRecordBuilder<String, Object> rowToProducerRecord(Row row, AsyncMigrationJob job,
                                                                         AsyncMigrationContext context) {
    String tenantId = TenantTool.tenantId(context.getOkapiHeaders());
    return new KafkaProducerRecordBuilder<String, Object>(tenantId)
      .key(row.getUUID("id").toString())
      .value(asyncMigrationEvent(job, tenantId))
      .header(ASYNC_MIGRATION_JOB_ID_HEADER, job.getId())
      .header(ASYNC_MIGRATION_JOB_NAME, context.getMigrationName());
  }
}
