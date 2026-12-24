package org.folio.services.migration.async;

import static org.folio.rest.jaxrs.model.AsyncMigrationJob.JobStatus.CANCELLED;
import static org.folio.services.migration.async.AsyncMigrationJobService.AUTO_START_MIGRATIONS;
import static org.folio.services.migration.async.AsyncMigrationJobService.buildInitialJob;
import static org.folio.services.migration.async.AsyncMigrationJobService.findCount;
import static org.folio.services.migration.async.AsyncMigrationJobService.isAutoStartedJobOf;

import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.commons.collections4.map.CaseInsensitiveMap;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.folio.persist.AsyncMigrationJobRepository;
import org.folio.rest.jaxrs.model.AsyncMigrationJob;
import org.folio.rest.persist.Conn;
import org.folio.rest.persist.PostgresClient;

/**
 * Checks the automatically started migrations of every tenant when the module starts.
 * A migration whose publishing was interrupted (the module stopped before all ids were published) is cancelled
 * and started again by a new job, up to {@link AsyncMigrationSettings#autoStartMaxAttempts()} automatic jobs
 * per migration. Messages of the cancelled job are dropped by the consumers.
 *
 * <p>The publishing transaction holds an advisory lock, so a job is "In progress" without the lock only if its
 * publisher is gone. The check of a tenant holds an advisory lock too, so only one module instance checks a tenant
 * at the same time.
 */
public class AsyncMigrationStartupCheck {

  static final long NEW_JOB_GRACE_PERIOD_MS = 60_000;
  private static final Logger log = LogManager.getLogger(AsyncMigrationStartupCheck.class);
  private static final AtomicBoolean STARTED = new AtomicBoolean();
  private static final String TENANT_HEADER = "x-okapi-tenant";
  private static final String TENANT_SCHEMAS_SQL = "SELECT n.nspname AS schema_name FROM pg_namespace n"
    + " JOIN pg_class c ON c.relnamespace = n.oid"
    + " WHERE c.relname = '" + AsyncMigrationJobRepository.TABLE_NAME + "' AND right(n.nspname, $1) = $2"
    + " ORDER BY n.nspname";
  private static final String SELECT_JOBS_SQL = "SELECT jsonb FROM %s.%s FOR UPDATE";
  private static final String UPDATE_JOB_SQL = "UPDATE %s.%s SET jsonb = $1 WHERE id = $2";
  private static final String PUBLISHING_LOCK_HELD_SQL = "SELECT EXISTS (SELECT 1 FROM pg_locks"
    + " WHERE locktype = 'advisory' AND granted"
    + " AND database = (SELECT oid FROM pg_database WHERE datname = current_database())"
    + " AND classid = hashtext('mod-inventory-storage.async-migration')::oid"
    + " AND objid = hashtext($1)::oid AND objsubid = 2) AS held";

  private final Context vertxContext;
  private final AsyncMigrationSettings settings;

  public AsyncMigrationStartupCheck(Context vertxContext, AsyncMigrationSettings settings) {
    this.vertxContext = vertxContext;
    this.settings = settings;
  }

  /**
   * Runs the check once per JVM. Never fails, errors are only logged.
   */
  public static void runOnce(Context vertxContext) {
    if (!STARTED.compareAndSet(false, true)) {
      return;
    }
    new AsyncMigrationStartupCheck(vertxContext, AsyncMigrationSettings.fromEnvironment()).run()
      .onFailure(error -> log.error("runOnce:: Unable to check async migrations", error));
  }

  public Future<Void> run() {
    var suffix = "_" + PostgresClient.getModuleName();
    return PostgresClient.getInstance(vertxContext.owner())
      .execute(TENANT_SCHEMAS_SQL, Tuple.of(suffix.length(), suffix))
      .compose(rows -> {
        Future<Void> result = Future.succeededFuture();
        for (Row row : rows) {
          var schemaName = row.getString("schema_name");
          var tenantId = schemaName.substring(0, schemaName.length() - suffix.length());
          result = result.compose(notUsed -> checkTenant(tenantId)
            .recover(error -> {
              log.error("run:: Unable to check async migrations [tenant={}]", tenantId, error);
              return Future.succeededFuture();
            }));
        }
        return result;
      });
  }

  public Future<Void> checkTenant(String tenantId) {
    var headers = tenantHeaders(tenantId);
    var postgresClient = PostgresClient.getInstance(vertxContext.owner(), tenantId);
    var schemaName = postgresClient.getSchemaName();

    return postgresClient.withTrans(conn -> AsyncMigrationLocks.tryLock(conn,
          AsyncMigrationLocks.startupCheckKey(schemaName))
        .compose(locked -> {
          if (!Boolean.TRUE.equals(locked)) {
            log.info("checkTenant:: Another module instance checks the tenant [tenant={}]", tenantId);
            return Future.succeededFuture(List.<AsyncMigrationJob>of());
          }
          return checkJobs(conn, schemaName);
        }))
      .onSuccess(jobsToStart -> {
        var jobService = new AsyncMigrationJobService(vertxContext, headers);
        jobsToStart.forEach(job -> {
          log.info("checkTenant:: Starting migration again [tenant={}, migration={}, jobId={}]",
            tenantId, job.getMigrations(), job.getId());
          jobService.startJob(job);
        });
      })
      .mapEmpty();
  }

  /**
   * Updates the jobs in the transaction and returns the new jobs to start after the commit.
   */
  private Future<List<AsyncMigrationJob>> checkJobs(Conn conn, String schemaName) {
    return conn.execute(SELECT_JOBS_SQL.formatted(schemaName, AsyncMigrationJobRepository.TABLE_NAME))
      .compose(rows -> {
        var jobs = new ArrayList<AsyncMigrationJob>();
        rows.forEach(row -> jobs.add(row.getJsonObject("jsonb").mapTo(AsyncMigrationJob.class)));
        var jobsToStart = new ArrayList<AsyncMigrationJob>();
        Future<Void> result = Future.succeededFuture();
        for (var migrationName : AUTO_START_MIGRATIONS) {
          result = result.compose(notUsed -> checkMigration(conn, schemaName, migrationName, jobs, jobsToStart));
        }
        return result.map(jobsToStart);
      });
  }

  private Future<Void> checkMigration(Conn conn, String schemaName, String migrationName,
                                      List<AsyncMigrationJob> jobs, List<AsyncMigrationJob> jobsToStart) {
    var autoStartedJobs = jobs.stream()
      .filter(job -> isAutoStartedJobOf(job, migrationName))
      .sorted(Comparator.comparing(AsyncMigrationJob::getSubmittedDate,
        Comparator.nullsFirst(Comparator.naturalOrder())))
      .toList();
    if (autoStartedJobs.isEmpty()) {
      return Future.succeededFuture();
    }
    var lastJob = autoStartedJobs.getLast();
    var attempts = autoStartedJobs.size();
    return switch (lastJob.getJobStatus()) {
      case COMPLETED, COMPLETED_WITH_ERRORS, CANCELLED, IDS_PUBLISHED -> Future.succeededFuture();
      case PENDING_CANCEL -> checkPendingCancel(conn, schemaName, migrationName, lastJob);
      case IN_PROGRESS -> checkInProgress(conn, schemaName, migrationName, lastJob, attempts, jobsToStart);
      case ID_PUBLISHING_FAILED -> restart(conn, schemaName, migrationName, null, attempts, jobsToStart);
    };
  }

  private Future<Void> checkPendingCancel(Conn conn, String schemaName, String migrationName,
                                          AsyncMigrationJob job) {
    return isPublishing(conn, schemaName, migrationName)
      .compose(publishing -> {
        if (Boolean.TRUE.equals(publishing)) {
          return Future.succeededFuture();
        }
        log.info("checkPendingCancel:: Cancelling a job whose publisher is gone [migration={}, jobId={}]",
          migrationName, job.getId());
        return cancel(conn, schemaName, job);
      });
  }

  private Future<Void> checkInProgress(Conn conn, String schemaName, String migrationName, AsyncMigrationJob job,
                                       int attempts, List<AsyncMigrationJob> jobsToStart) {
    return isPublishing(conn, schemaName, migrationName)
      .compose(publishing -> {
        if (Boolean.TRUE.equals(publishing) || isJustSubmitted(job, migrationName)) {
          return Future.succeededFuture();
        }
        return restart(conn, schemaName, migrationName, job, attempts, jobsToStart);
      });
  }

  private Future<Void> restart(Conn conn, String schemaName, String migrationName, AsyncMigrationJob interruptedJob,
                               int attempts, List<AsyncMigrationJob> jobsToStart) {
    var maxAttempts = settings.autoStartMaxAttempts();
    if (attempts >= maxAttempts) {
      log.error("restart:: The migration is not started again, the limit of {} automatic starts is reached;"
          + " start it with POST /inventory-storage/migrations/jobs [migration={}]", maxAttempts, migrationName);
      return Future.succeededFuture();
    }
    var newJob = buildInitialJob(List.of(migrationName), true);
    Future<Void> result = Future.succeededFuture();
    if (interruptedJob != null) {
      log.warn("restart:: Job {} is replaced by job {} after interrupted publishing [migration={}]",
        interruptedJob.getId(), newJob.getId(), migrationName);
      result = cancel(conn, schemaName, interruptedJob);
    }
    return result
      .compose(notUsed -> conn.save(AsyncMigrationJobRepository.TABLE_NAME, newJob.getId(), newJob))
      .onSuccess(notUsed -> jobsToStart.add(newJob))
      .mapEmpty();
  }

  private static Future<Void> cancel(Conn conn, String schemaName, AsyncMigrationJob job) {
    job.withJobStatus(CANCELLED).setFinishedDate(new Date());
    return conn.execute(UPDATE_JOB_SQL.formatted(schemaName, AsyncMigrationJobRepository.TABLE_NAME),
        Tuple.of(JsonObject.mapFrom(job), UUID.fromString(job.getId())))
      .mapEmpty();
  }

  /**
   * A job saved shortly before has no total until its publisher counts the records; it is not interrupted.
   */
  private static boolean isJustSubmitted(AsyncMigrationJob job, String migrationName) {
    return findCount(job.getTotal(), migrationName).isEmpty()
           && job.getSubmittedDate() != null
           && System.currentTimeMillis() - job.getSubmittedDate().getTime() < NEW_JOB_GRACE_PERIOD_MS;
  }

  private static Future<Boolean> isPublishing(Conn conn, String schemaName, String migrationName) {
    return conn.execute(PUBLISHING_LOCK_HELD_SQL,
        Tuple.of(AsyncMigrationLocks.publishingKey(schemaName, migrationName)))
      .map(rows -> rows.iterator().next().getBoolean("held"));
  }

  static Map<String, String> tenantHeaders(String tenantId) {
    var headers = new CaseInsensitiveMap<String, String>();
    headers.put(TENANT_HEADER, tenantId);
    return headers;
  }
}
