package org.folio.services.migration.async;

import static io.vertx.core.Future.succeededFuture;
import static java.lang.String.format;
import static java.util.UUID.randomUUID;
import static org.folio.rest.jaxrs.model.AsyncMigrationJob.JobStatus.CANCELLED;
import static org.folio.rest.jaxrs.model.AsyncMigrationJob.JobStatus.COMPLETED;
import static org.folio.rest.jaxrs.model.AsyncMigrationJob.JobStatus.COMPLETED_WITH_ERRORS;
import static org.folio.rest.jaxrs.model.AsyncMigrationJob.JobStatus.IDS_PUBLISHED;
import static org.folio.rest.jaxrs.model.AsyncMigrationJob.JobStatus.ID_PUBLISHING_FAILED;
import static org.folio.rest.jaxrs.model.AsyncMigrationJob.JobStatus.IN_PROGRESS;
import static org.folio.rest.jaxrs.model.AsyncMigrationJob.JobStatus.PENDING_CANCEL;
import static org.folio.services.migration.async.StatisticalCodesMigrationConfig.HOLDINGS_STATISTICAL_CODES_CONFIG;
import static org.folio.services.migration.async.StatisticalCodesMigrationConfig.INSTANCE_STATISTICAL_CODES_CONFIG;

import io.vertx.core.Context;
import io.vertx.core.Future;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.folio.persist.AsyncMigrationJobRepository;
import org.folio.rest.jaxrs.model.AsyncMigrationJob;
import org.folio.rest.jaxrs.model.AsyncMigrationJob.JobStatus;
import org.folio.rest.jaxrs.model.AsyncMigrationJobCollection;
import org.folio.rest.jaxrs.model.AsyncMigrationJobCounts;
import org.folio.rest.jaxrs.model.AsyncMigrationJobRequest;
import org.folio.rest.jaxrs.model.AsyncMigrations;
import org.folio.rest.persist.Criteria.Criterion;
import org.folio.rest.support.PostgresClientFactory;
import org.folio.services.migration.MigrationName;

public final class AsyncMigrationJobService {

  /**
   * Migrations started automatically after the upgrade from Sunflower, one job per migration.
   */
  public static final List<String> AUTO_START_MIGRATIONS = List.of(
    MigrationName.INSTANCE_STATISTICAL_CODES.getValue(),
    MigrationName.HOLDINGS_STATISTICAL_CODES.getValue(),
    MigrationName.ITEM_DATA_MIGRATION.getValue());

  /**
   * Statuses of a job that is not finished yet; such a job gets "Completed" or "Completed with errors"
   * when all its records are handled.
   */
  public static final Set<JobStatus> ACTIVE_STATUSES = Set.of(IN_PROGRESS, IDS_PUBLISHED);

  /**
   * Statuses of a job whose messages are processed by the consumers. A job can get "Completed" before its last
   * messages are processed: Kafka delivers at least once, so the records delivered again (after an error,
   * a rebalance or a restart) are counted again. Such messages are still processed, the processing is idempotent.
   * The messages of a cancelled, cancelling or failed job are dropped.
   */
  public static final Set<JobStatus> PROCESSED_STATUSES =
    Set.of(IN_PROGRESS, IDS_PUBLISHED, COMPLETED, COMPLETED_WITH_ERRORS);

  private static final Logger log = LogManager.getLogger(AsyncMigrationJobService.class);
  private static final List<AsyncMigrationJobRunner> MIGRATION_JOB_RUNNERS = List
    .of(new ShelvingOrderMigrationJobRunner(),
      new ItemDataMigrationJobRunner(),
      new StatisticalCodesMigrationJobRunner(INSTANCE_STATISTICAL_CODES_CONFIG),
      new StatisticalCodesMigrationJobRunner(HOLDINGS_STATISTICAL_CODES_CONFIG));
  private static final int PUBLISHED_CHECKPOINT = 1000;

  private final AsyncMigrationJobRepository migrationJobRepository;
  private final AsyncMigrationContext migrationContext;

  public AsyncMigrationJobService(Context vertxContext, Map<String, String> okapiHeaders) {
    this.migrationJobRepository = new AsyncMigrationJobRepository(vertxContext, okapiHeaders);
    var postgresClient = PostgresClientFactory.getInstance(vertxContext, okapiHeaders);
    this.migrationContext = new AsyncMigrationContext(vertxContext, okapiHeaders, postgresClient);
  }

  public static AsyncMigrations getAvailableMigrations() {
    AsyncMigrations migrations = new AsyncMigrations();
    MIGRATION_JOB_RUNNERS.stream()
      .map(jobs -> new AsyncMigrationJobRequest()
        .withMigrations(Collections.singletonList(jobs.getMigrationName()))
        .withAffectedEntities(jobs.getAffectedEntities()))
      .forEach(migration -> {
        migrations.getAsyncMigrations().add(migration);
        migrations.setTotalRecords(migrations.getTotalRecords() + 1);
      });
    return migrations;
  }

  public Future<AsyncMigrationJobCollection> getAllAsyncJobs() {
    return migrationJobRepository.get(new Criterion())
      .map(list -> new AsyncMigrationJobCollection()
        .withJobs(list)
        .withTotalRecords(list.size()));
  }

  public Future<AsyncMigrationJob> getAsyncJob(String jobId) {
    return migrationJobRepository.getById(jobId);
  }

  public Future<AsyncMigrationJob> submitAsyncMigration(AsyncMigrationJobRequest jobRequest) {
    if (!isJobAvailable(jobRequest)) {
      return Future.failedFuture(
        new IllegalArgumentException(format("One or more migrations are not available. Migrations: %s",
          String.join(" ", jobRequest.getMigrations()))));
    }
    return saveAndStart(buildInitialJob(jobRequest.getMigrations(), false));
  }

  /**
   * Starts every migration of {@link #AUTO_START_MIGRATIONS} that has no automatically started job yet.
   * Each migration gets its own job. Errors are only logged.
   */
  public Future<Void> autoStartMigrations() {
    return migrationJobRepository.get(new Criterion())
      .compose(jobs -> {
        var starts = AUTO_START_MIGRATIONS.stream()
          .filter(migrationName -> jobs.stream().noneMatch(job -> isAutoStartedJobOf(job, migrationName)))
          .map(migrationName -> startAutoStartedJob(migrationName)
            .onSuccess(job -> log.info("autoStartMigrations:: Migration started [migration={}, jobId={}]",
              migrationName, job.getId()))
            .<Void>mapEmpty()
            .recover(error -> {
              log.error("autoStartMigrations:: Unable to start migration [migration={}]", migrationName, error);
              return succeededFuture();
            }))
          .toList();
        return Future.join(starts).<Void>mapEmpty();
      })
      .recover(error -> {
        log.error("autoStartMigrations:: Unable to start migrations", error);
        return succeededFuture();
      });
  }

  /**
   * Creates and starts a new automatically started job of the migration.
   */
  public Future<AsyncMigrationJob> startAutoStartedJob(String migrationName) {
    return saveAndStart(buildInitialJob(List.of(migrationName), true));
  }

  /**
   * Starts the publishing of an already saved job.
   */
  public void startJob(AsyncMigrationJob job) {
    MIGRATION_JOB_RUNNERS.stream()
      .filter(runner -> job.getMigrations().contains(runner.getMigrationName()))
      .forEach(runner -> runner.startAsyncMigration(job,
        new AsyncMigrationContext(migrationContext, runner.getMigrationName())));
  }

  /**
   * Cancels the job. While ids are published, the job gets "Pending cancel" and the publisher sets "Cancelled"
   * when it stops. After the publishing the job is cancelled at once. Final statuses are not changed.
   */
  public Future<AsyncMigrationJob> cancelAsyncMigration(String jobId) {
    return migrationJobRepository.fetchAndUpdate(jobId, job -> {
      if (job.getJobStatus() == IN_PROGRESS) {
        job.setJobStatus(PENDING_CANCEL);
      } else if (job.getJobStatus() == IDS_PUBLISHED) {
        job.withJobStatus(CANCELLED).setFinishedDate(new Date());
      }
      return job;
    });
  }

  /**
   * Publishing of the job failed or was stopped: "Pending cancel" becomes "Cancelled",
   * "In progress" becomes "Id publishing failed". Other statuses are not changed.
   */
  public Future<AsyncMigrationJob> logJobFail(String jobId) {
    return migrationJobRepository.fetchAndUpdate(jobId, job -> {
      if (job.getJobStatus() == PENDING_CANCEL) {
        job.withJobStatus(CANCELLED).setFinishedDate(new Date());
      } else if (job.getJobStatus() == IN_PROGRESS) {
        job.withJobStatus(ID_PUBLISHING_FAILED).setFinishedDate(new Date());
      }
      return job;
    }).onFailure(error -> log.error("logJobFail:: Unable to update the job [jobId={}]", jobId, error));
  }

  /**
   * Stores the number of records the migration has to process. Fails if the job was cancelled or failed,
   * so the publisher does not start for such a job.
   */
  public Future<AsyncMigrationJob> logTotal(String migrationName, long total, String jobId) {
    return migrationJobRepository.fetchAndUpdate(jobId, job -> {
      if (job.getJobStatus() == IN_PROGRESS) {
        setCount(job.getTotal(), migrationName, (int) total);
        updateCompletion(job);
      }
      return job;
    }).compose(AsyncMigrationJobService::failIfNotPublishing);
  }

  /**
   * Stores the number of published records of the migration every {@value #PUBLISHED_CHECKPOINT} records.
   * Fails if the job was cancelled or failed, which stops the publishing.
   */
  public Future<AsyncMigrationJob> logJobDetails(String migrationName, AsyncMigrationJob migrationJob, Long records) {
    if (records % PUBLISHED_CHECKPOINT != 0) {
      return succeededFuture(migrationJob);
    }
    return migrationJobRepository
      .fetchAndUpdate(migrationJob.getId(), job -> {
        if (getCount(job.getPublished(), migrationName) < records) {
          setCount(job.getPublished(), migrationName, records.intValue());
        }
        return job;
      })
      .compose(AsyncMigrationJobService::failIfNotPublishing);
  }

  /**
   * Stores the final number of published records of the migration. The job gets "Ids published" when all
   * its migrations are published, or "Cancelled" if it was cancelled meanwhile. Final statuses are not changed.
   */
  public Future<AsyncMigrationJob> logPublishingCompleted(String migrationName, Long recordsPublished,
                                                          String jobId) {
    return migrationJobRepository
      .fetchAndUpdate(jobId, job -> {
        setCount(job.getPublished(), migrationName, recordsPublished.intValue());
        if (job.getJobStatus() == PENDING_CANCEL) {
          job.withJobStatus(CANCELLED).setFinishedDate(new Date());
        } else if (job.getJobStatus() == IN_PROGRESS && allPublished(job)) {
          job.setJobStatus(IDS_PUBLISHED);
        }
        updateCompletion(job);
        return job;
      })
      .onFailure(error -> log.error("logPublishingCompleted:: Unable to update the job [jobId={}]", jobId, error));
  }

  /**
   * Adds the processed and failed records of the migration and completes the job when all records are handled.
   */
  public Future<AsyncMigrationJob> logJobProcessed(String migrationName, String jobId, int processed, int failed) {
    return migrationJobRepository
      .fetchAndUpdate(jobId, job -> {
        addCount(job.getProcessed(), migrationName, processed);
        if (failed > 0) {
          addCount(job.getFailed(), migrationName, failed);
        }
        updateCompletion(job);
        return job;
      });
  }

  /**
   * Sets "Completed" or "Completed with errors" when every migration of an active job has its total
   * and all those records are processed or failed. A "Completed" job gets "Completed with errors" when failed
   * records are counted after the completion (see {@link #PROCESSED_STATUSES}); its finished date is not changed.
   */
  static void updateCompletion(AsyncMigrationJob job) {
    if (job.getJobStatus() == COMPLETED) {
      if (totalFailed(job) > 0) {
        job.setJobStatus(COMPLETED_WITH_ERRORS);
      }
      return;
    }
    if (!ACTIVE_STATUSES.contains(job.getJobStatus())) {
      return;
    }
    for (var migrationName : job.getMigrations()) {
      var total = findCount(job.getTotal(), migrationName);
      if (total.isEmpty()
          || getCount(job.getProcessed(), migrationName) + getCount(job.getFailed(), migrationName) < total.get()) {
        return;
      }
    }
    job.withJobStatus(totalFailed(job) > 0 ? COMPLETED_WITH_ERRORS : COMPLETED).setFinishedDate(new Date());
  }

  private static int totalFailed(AsyncMigrationJob job) {
    return job.getFailed().stream().mapToInt(AsyncMigrationJobCounts::getCount).sum();
  }

  static boolean isAutoStartedJobOf(AsyncMigrationJob job, String migrationName) {
    return Boolean.TRUE.equals(job.getAutoStarted()) && job.getMigrations().contains(migrationName);
  }

  static Optional<Integer> findCount(List<AsyncMigrationJobCounts> counts, String migrationName) {
    return counts.stream()
      .filter(c -> migrationName.equals(c.getMigrationName()))
      .map(AsyncMigrationJobCounts::getCount)
      .findFirst();
  }

  private static int getCount(List<AsyncMigrationJobCounts> counts, String migrationName) {
    return findCount(counts, migrationName).orElse(0);
  }

  private static void setCount(List<AsyncMigrationJobCounts> counts, String migrationName, int count) {
    counts.stream()
      .filter(c -> migrationName.equals(c.getMigrationName()))
      .findFirst()
      .ifPresentOrElse(c -> c.setCount(count),
        () -> counts.add(new AsyncMigrationJobCounts().withMigrationName(migrationName).withCount(count)));
  }

  private static void addCount(List<AsyncMigrationJobCounts> counts, String migrationName, int delta) {
    setCount(counts, migrationName, getCount(counts, migrationName) + delta);
  }

  private static boolean allPublished(AsyncMigrationJob job) {
    return job.getMigrations().stream().allMatch(migrationName -> {
      var total = findCount(job.getTotal(), migrationName);
      return total.isPresent() && getCount(job.getPublished(), migrationName) >= total.get();
    });
  }

  private static Future<AsyncMigrationJob> failIfNotPublishing(AsyncMigrationJob job) {
    // the consumers may complete the job before the publisher stores its last checkpoint
    if (job.getJobStatus() == IN_PROGRESS || job.getJobStatus() == COMPLETED
        || job.getJobStatus() == COMPLETED_WITH_ERRORS) {
      return succeededFuture(job);
    }
    return Future.failedFuture(new IllegalStateException(
      "The job is not in progress [jobId=" + job.getId() + ", status=" + job.getJobStatus() + "]"));
  }

  private Future<AsyncMigrationJob> saveAndStart(AsyncMigrationJob job) {
    return migrationJobRepository.save(job.getId(), job)
      .map(notUsed -> {
        startJob(job);
        return job;
      });
  }

  private boolean isJobAvailable(AsyncMigrationJobRequest jobRequest) {
    var availableMigrations = getAvailableMigrations().getAsyncMigrations()
      .stream().flatMap(v -> Stream.of(v.getMigrations())).toList()
      .stream().flatMap(List::stream).toList();
    return new HashSet<>(availableMigrations).containsAll(jobRequest.getMigrations());
  }

  static AsyncMigrationJob buildInitialJob(List<String> migrations, boolean autoStarted) {
    var jobRunners = MIGRATION_JOB_RUNNERS.stream()
      .filter(runner -> migrations.contains(runner.getMigrationName()))
      .toList();
    var affectedEntities = new HashSet<String>();
    jobRunners.forEach(asyncMigrationJobRunner -> affectedEntities.addAll(asyncMigrationJobRunner
      .getAffectedEntities()
      .stream().map(Enum::name)
      .toList()));
    return new AsyncMigrationJob()
      .withJobStatus(IN_PROGRESS)
      .withMigrations(migrations)
      .withSubmittedDate(new Date())
      .withAffectedEntities(new ArrayList<>(affectedEntities))
      .withAutoStarted(autoStarted)
      .withId(randomUUID().toString());
  }
}
