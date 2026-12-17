package org.folio.rest.api;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.folio.okapi.common.XOkapiHeaders.TENANT;
import static org.folio.rest.jaxrs.model.AsyncMigrationJob.JobStatus.CANCELLED;
import static org.folio.rest.jaxrs.model.AsyncMigrationJob.JobStatus.COMPLETED;
import static org.folio.rest.jaxrs.model.AsyncMigrationJob.JobStatus.COMPLETED_WITH_ERRORS;
import static org.folio.rest.jaxrs.model.AsyncMigrationJob.JobStatus.IDS_PUBLISHED;
import static org.folio.rest.jaxrs.model.AsyncMigrationJob.JobStatus.ID_PUBLISHING_FAILED;
import static org.folio.rest.jaxrs.model.AsyncMigrationJob.JobStatus.IN_PROGRESS;
import static org.folio.rest.jaxrs.model.AsyncMigrationJob.JobStatus.PENDING_CANCEL;
import static org.folio.rest.persist.PgUtil.postgresClient;
import static org.folio.services.migration.MigrationName.INSTANCE_STATISTICAL_CODES;
import static org.folio.services.migration.async.AsyncMigrationJobService.AUTO_START_MIGRATIONS;
import static org.folio.utility.ModuleUtility.getVertx;
import static org.folio.utility.RestUtility.TENANT_ID;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;

import io.vertx.core.Context;
import io.vertx.core.Promise;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.apache.commons.collections4.map.CaseInsensitiveMap;
import org.folio.persist.AsyncMigrationJobRepository;
import org.folio.rest.jaxrs.model.AsyncMigrationJob;
import org.folio.rest.jaxrs.model.AsyncMigrationJob.JobStatus;
import org.folio.rest.jaxrs.model.AsyncMigrationJobCounts;
import org.folio.rest.persist.Criteria.Criterion;
import org.folio.rest.persist.PostgresClient;
import org.folio.services.migration.async.AsyncMigrationJobService;
import org.folio.services.migration.async.AsyncMigrationSettings;
import org.folio.services.migration.async.AsyncMigrationStartupCheck;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class AsyncMigrationAutoStartTest extends TestBaseWithInventoryUtil {

  private static final String MIGRATION = INSTANCE_STATISTICAL_CODES.getValue();
  private static final Set<JobStatus> DONE = Set.of(COMPLETED, COMPLETED_WITH_ERRORS, CANCELLED);
  private static final Date LONG_AGO = new Date(System.currentTimeMillis() - 3_600_000);

  private final PostgresClient pg = postgresClient(getContext(), okapiHeaders());
  private final AsyncMigrationJobRepository repository = new AsyncMigrationJobRepository(getContext(), okapiHeaders());

  @Before
  public void setUp() {
    deleteJobs();
  }

  @After
  public void tearDown() {
    awaitAllJobsDone();
    deleteJobs();
  }

  @Test
  public void autoStartCreatesOneJobPerMigrationOnlyOnce() {
    get(jobService().autoStartMigrations());
    get(jobService().autoStartMigrations());

    var jobs = jobs();
    assertThat(jobs, hasSize(3));
    assertThat(jobs.stream().map(job -> job.getMigrations().getFirst()).toList(),
      containsInAnyOrder(AUTO_START_MIGRATIONS.toArray()));
    assertThat(jobs.stream().allMatch(AsyncMigrationJob::getAutoStarted), is(true));
    awaitAllJobsDone();
    jobs().forEach(job -> assertThat(job.getJobStatus(), is(COMPLETED)));
  }

  @Test
  public void interruptedPublishingIsStartedAgain() {
    var interrupted = saveJob(IN_PROGRESS, LONG_AGO);

    get(startupCheck(3).checkTenant(TENANT_ID));

    assertThat(job(interrupted.getId()).getJobStatus(), is(CANCELLED));
    var newJobs = jobs().stream().filter(job -> !job.getId().equals(interrupted.getId())).toList();
    assertThat(newJobs, hasSize(1));
    assertThat(newJobs.getFirst().getAutoStarted(), is(true));
    await().atMost(30, SECONDS).until(() -> job(newJobs.getFirst().getId()).getJobStatus() == COMPLETED);
  }

  @Test
  public void failedPublishingIsStartedAgain() {
    saveJob(ID_PUBLISHING_FAILED, LONG_AGO);

    get(startupCheck(3).checkTenant(TENANT_ID));

    assertThat(jobs(), hasSize(2));
  }

  @Test
  public void attemptLimitStopsRestarts() {
    saveJob(ID_PUBLISHING_FAILED, LONG_AGO);
    saveJob(ID_PUBLISHING_FAILED, LONG_AGO);
    saveJob(ID_PUBLISHING_FAILED, new Date());

    get(startupCheck(3).checkTenant(TENANT_ID));

    assertThat(jobs(), hasSize(3));
  }

  @Test
  public void justSubmittedJobIsNotTouched() {
    var job = saveJob(IN_PROGRESS, new Date());

    get(startupCheck(3).checkTenant(TENANT_ID));

    assertThat(job(job.getId()).getJobStatus(), is(IN_PROGRESS));
    assertThat(jobs(), hasSize(1));
    deleteJobs();
  }

  @Test
  public void publishedJobIsNotTouched() {
    var job = saveJob(IDS_PUBLISHED, LONG_AGO);

    get(startupCheck(3).checkTenant(TENANT_ID));

    assertThat(job(job.getId()).getJobStatus(), is(IDS_PUBLISHED));
    assertThat(jobs(), hasSize(1));
    deleteJobs();
  }

  @Test
  public void pendingCancelWithoutPublisherIsCancelled() {
    var job = saveJob(PENDING_CANCEL, LONG_AGO);

    get(startupCheck(3).checkTenant(TENANT_ID));

    assertThat(job(job.getId()).getJobStatus(), is(CANCELLED));
    assertThat(jobs(), hasSize(1));
  }

  @Test
  public void jobWithLivePublisherIsNotTouched() {
    final var job = saveJob(IN_PROGRESS, LONG_AGO);
    final var lockKey = pg.getSchemaName() + ":publishing:" + MIGRATION;
    final var locked = new CompletableFuture<Void>();
    final var release = Promise.<Void>promise();
    final var tx = pg.withTrans(conn -> conn.execute("SELECT pg_advisory_xact_lock("
          + "hashtext('mod-inventory-storage.async-migration'), hashtext('" + lockKey + "'))")
      .compose(notUsed -> {
        locked.complete(null);
        return release.future();
      }));
    get(locked);

    get(startupCheck(3).checkTenant(TENANT_ID));
    release.complete();
    get(tx);

    assertThat(job(job.getId()).getJobStatus(), is(IN_PROGRESS));
    assertThat(jobs(), hasSize(1));
    deleteJobs();
  }

  @Test
  public void manualJobsAreNotChecked() {
    var job = newJob(MIGRATION, IN_PROGRESS, LONG_AGO, false);
    get(repository.save(job.getId(), job));

    get(startupCheck(3).checkTenant(TENANT_ID));

    assertThat(job(job.getId()).getJobStatus(), is(IN_PROGRESS));
    assertThat(jobs(), hasSize(1));
    deleteJobs();
  }

  private AsyncMigrationJob saveJob(JobStatus status, Date submittedDate) {
    var job = newJob(MIGRATION, status, submittedDate, true);
    if (status != IN_PROGRESS) {
      job.getTotal().add(new AsyncMigrationJobCounts().withMigrationName(MIGRATION).withCount(10));
    }
    get(repository.save(job.getId(), job));
    return job;
  }

  private AsyncMigrationStartupCheck startupCheck(int maxAttempts) {
    return new AsyncMigrationStartupCheck(getContext(), new AsyncMigrationSettings(5, maxAttempts, 0));
  }

  private AsyncMigrationJobService jobService() {
    return new AsyncMigrationJobService(getContext(), okapiHeaders());
  }

  private AsyncMigrationJob job(String id) {
    return get(repository.getById(id));
  }

  private List<AsyncMigrationJob> jobs() {
    return get(repository.get(new Criterion()));
  }

  private void awaitAllJobsDone() {
    await().atMost(30, SECONDS).until(() -> jobs().stream().allMatch(job -> DONE.contains(job.getJobStatus())
      || job.getJobStatus() == ID_PUBLISHING_FAILED));
  }

  private void deleteJobs() {
    get(pg.execute("DELETE FROM " + pg.getSchemaName() + ".async_migration_job"));
  }

  private static Map<String, String> okapiHeaders() {
    return new CaseInsensitiveMap<>(Map.of(TENANT.toLowerCase(), TENANT_ID));
  }

  private static Context getContext() {
    return getVertx().getOrCreateContext();
  }

  private static AsyncMigrationJob newJob(String migration, JobStatus status, Date submittedDate,
                                          boolean autoStarted) {
    return new AsyncMigrationJob()
      .withId(UUID.randomUUID().toString())
      .withMigrations(List.of(migration))
      .withJobStatus(status)
      .withSubmittedDate(submittedDate)
      .withAutoStarted(autoStarted);
  }
}
