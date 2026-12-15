package org.folio.rest.api;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.folio.okapi.common.XOkapiHeaders.TENANT;
import static org.folio.rest.jaxrs.model.AsyncMigrationJob.JobStatus.CANCELLED;
import static org.folio.rest.jaxrs.model.AsyncMigrationJob.JobStatus.COMPLETED;
import static org.folio.rest.jaxrs.model.AsyncMigrationJob.JobStatus.IN_PROGRESS;
import static org.folio.rest.persist.PgUtil.postgresClient;
import static org.folio.services.migration.MigrationName.HOLDINGS_STATISTICAL_CODES;
import static org.folio.services.migration.MigrationName.INSTANCE_STATISTICAL_CODES;
import static org.folio.services.migration.async.StateTableMigrationConfig.HOLDINGS_STATISTICAL_CODES_CONFIG;
import static org.folio.services.migration.async.StateTableMigrationConfig.INSTANCE_STATISTICAL_CODES_CONFIG;
import static org.folio.utility.ModuleUtility.getVertx;
import static org.folio.utility.RestUtility.TENANT_ID;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.is;

import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.apache.commons.collections4.map.CaseInsensitiveMap;
import org.folio.persist.AsyncMigrationJobRepository;
import org.folio.rest.jaxrs.model.AsyncMigrationJob;
import org.folio.rest.jaxrs.model.AsyncMigrationJobRequest;
import org.folio.rest.persist.PostgresClient;
import org.folio.services.migration.async.AsyncMigrationContext;
import org.folio.services.migration.async.BackgroundMigrationSettings;
import org.folio.services.migration.async.StateTableMigrationJobRunner;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class HoldingsStatisticalCodesMigrationTest extends TestBaseWithInventoryUtil {

  private static final String NAME = HOLDINGS_STATISTICAL_CODES.getValue();
  private static final String INSTANCE_NAME = INSTANCE_STATISTICAL_CODES.getValue();
  private static final String CODE_1 = "10000000-0000-4000-8000-000000000001";
  private static final String CODE_2 = "10000000-0000-4000-8000-000000000002";
  private static final String CODE_3 = "10000000-0000-4000-8000-000000000003";
  private static final String PARENT_INSTANCE_ID = "00000000-0000-4000-8000-0000000000aa";

  private final PostgresClient pg = postgresClient(getContext(), okapiHeaders());
  private final String schema = pg.getSchemaName();

  @Before
  public void setUp() {
    cleanUp();
    sql("INSERT INTO %s.statistical_code (id, jsonb) VALUES ('" + CODE_1 + "', "
      + "'{\"id\":\"" + CODE_1 + "\",\"code\":\"migtest1\",\"name\":\"migtest1\"}'::jsonb), "
      + "('" + CODE_2 + "', '{\"id\":\"" + CODE_2 + "\",\"code\":\"migtest2\",\"name\":\"migtest2\"}'::jsonb)");
    sql("INSERT INTO %s.instance (id, jsonb) VALUES ('" + PARENT_INSTANCE_ID + "', "
      + "'{\"id\":\"" + PARENT_INSTANCE_ID + "\",\"title\":\"parent\"}'::jsonb)");
  }

  @After
  public void tearDown() {
    cleanUp();
  }

  private void cleanUp() {
    sql("DELETE FROM %s.holdings_record_statistical_code");
    sql("DELETE FROM %s.holdings_record");
    sql("DELETE FROM %s.instance_statistical_code");
    sql("DELETE FROM %s.instance WHERE id = '" + PARENT_INSTANCE_ID + "'");
    sql("DELETE FROM %s.statistical_code WHERE jsonb->>'code' LIKE 'migtest%%'");
    sql("DELETE FROM %s.async_background_migration_state WHERE name = '" + NAME + "'");
  }

  @Test
  public void chunkBoundaries() {
    for (var count : new int[] {0, 2, 3, 5}) {
      cleanUp();
      sql("INSERT INTO %s.statistical_code (id, jsonb) VALUES ('" + CODE_1 + "', "
        + "'{\"id\":\"" + CODE_1 + "\",\"code\":\"migtest1\",\"name\":\"migtest1\"}'::jsonb)");
      sql("INSERT INTO %s.instance (id, jsonb) VALUES ('" + PARENT_INSTANCE_ID + "', "
        + "'{\"id\":\"" + PARENT_INSTANCE_ID + "\",\"title\":\"parent\"}'::jsonb)");
      for (int i = 1; i <= count; i++) {
        insertHoldings(i, "[\"" + CODE_1 + "\"]");
      }
      var job = submit(runner(), request(false, false));
      awaitState("COMPLETED");
      awaitJobCompleted(job);
      assertThat("rows for " + count, joinCount(), is((long) count));
      assertThat(stateLong("processed_count"), is((long) count));
      assertThat(stateLong("inserted_count"), is((long) count));
      assertThat(stateLong("skipped_count"), is(0L));
    }
  }

  @Test
  public void invalidIdsAreSkippedAndCaseIsNormalised() {
    sql("INSERT INTO %s.statistical_code (id, jsonb) VALUES ('" + CODE_3 + "', "
      + "'{\"id\":\"" + CODE_3 + "\",\"code\":\"migtest3\",\"name\":\"migtest3\"}'::jsonb)");
    insertHoldings(1, "[\"" + CODE_1 + "\", \"" + CODE_3 + "\"]");
    insertHoldings(2, "[\"" + CODE_1 + "\"]");
    insertHoldings(3, "[\"" + CODE_2.toUpperCase() + "\"]");
    insertHoldings(4, "[]");
    sql("DELETE FROM %s.holdings_record_statistical_code");
    sql("DELETE FROM %s.statistical_code WHERE id = '" + CODE_3 + "'");
    submit(runner(), request(false, false));
    awaitState("COMPLETED");
    assertThat(joinCount(), is(3L));
    assertThat(stateLong("inserted_count"), is(3L));
    assertThat(stateLong("skipped_count"), is(1L));
    assertThat(stateLong("processed_count"), is(3L));
  }

  @Test
  public void nullStatisticalCodeIdsAreSkippedByTrigger() {
    insertHoldings(1, "null");
    assertThat(joinCount(), is(0L));
    updateCodes(1, "[\"" + CODE_1 + "\", \"" + CODE_2 + "\"]");
    assertThat(joinCount(), is(2L));
    updateCodes(1, "null");
    assertThat(joinCount(), is(0L));
  }

  @Test
  public void duplicateStatisticalCodeIdsAreSkippedByTrigger() {
    var codes = "[\"" + CODE_1 + "\", \"" + CODE_2 + "\", \"" + CODE_1 + "\", \"" + CODE_1.toUpperCase() + "\"]";
    insertHoldings(1, codes);
    assertThat(joinCount(), is(2L));
    updateCodes(1, codes);
    assertThat(joinCount(), is(2L));
  }

  @Test
  public void jobReportsHoldingsAsAffectedEntity() {
    insertHoldings(1, "[\"" + CODE_1 + "\"]");
    var job = submit(runner(), request(false, false));
    awaitState("COMPLETED");
    awaitJobCompleted(job);
    assertThat(job.getAffectedEntities(), contains("HOLDINGS"));
    var stored = asyncMigration.getMigrationJob(job.getId());
    assertThat(stored.getAffectedEntities(), contains("HOLDINGS"));
    assertThat(stored.getJobStatus(), is(COMPLETED));
    assertThat(stateLong("processed_count"), is(1L));
  }

  @Test
  public void instanceStatisticalCodesAreNotTouched() {
    insertHoldings(1, "[\"" + CODE_1 + "\"]");
    sql("UPDATE %s.instance SET jsonb = jsonb || '{\"statisticalCodeIds\":[\"" + CODE_2 + "\"]}'::jsonb "
      + "WHERE id = '" + PARENT_INSTANCE_ID + "'");
    final var instanceRowsBefore = instanceJoinCount();
    assertThat(instanceRowsBefore, is(1L));
    final var instanceStateBefore = instanceStateCount();
    submit(runner(), request(false, false));
    awaitState("COMPLETED");
    assertThat(joinCount(), is(1L));
    assertThat(instanceJoinCount(), is(instanceRowsBefore));
    assertThat(instanceStateCount(), is(instanceStateBefore));
  }

  @Test
  public void repeatedPostOnCompletedReturnsSameJobAndCreatesNoRecord() {
    insertHoldings(1, "[\"" + CODE_1 + "\"]");
    var first = submit(runner(), request(false, false));
    awaitState("COMPLETED");
    var jobsBefore = jobCount();
    var second = submit(runner(), request(false, false));
    var third = submit(runner(), request(false, false));
    assertThat(second.getId(), is(first.getId()));
    assertThat(third.getId(), is(first.getId()));
    assertThat(jobCount(), is(jobsBefore));
    assertThat(joinCount(), is(0L));
    assertThat(stateLong("processed_count"), is(1L));
  }

  @Test
  public void postOnStartedWithoutResumeReturnsCurrentJob() {
    var current = job();
    get(new AsyncMigrationJobRepository(getContext(), okapiHeaders()).save(current.getId(), current));
    sql("INSERT INTO %s.async_background_migration_state (name, status, job_id) VALUES ('" + NAME
      + "', 'STARTED', '" + current.getId() + "')");
    insertHoldings(1, "[\"" + CODE_1 + "\"]");
    var jobsBefore = jobCount();
    var returned = submit(runner(), request(false, false));
    assertThat(returned.getId(), is(current.getId()));
    assertThat(jobCount(), is(jobsBefore));
    assertThat(joinCount(), is(0L));
  }

  @Test
  public void resumeContinuesFromCursor() {
    for (int i = 1; i <= 4; i++) {
      insertHoldings(i, "[\"" + CODE_1 + "\"]");
    }
    sql("INSERT INTO %s.async_background_migration_state (name, status, last_processed_id, processed_count) VALUES ('"
      + NAME + "', 'FAILED', '" + holdingsId(2) + "', 2)");
    var job = submit(runner(), request(true, false));
    awaitState("COMPLETED");
    awaitJobCompleted(job);
    assertThat(joinCount(), is(2L));
    assertThat(stateLong("processed_count"), is(4L));
  }

  @Test
  public void resumeFromStartedContinuesFromCursor() {
    for (int i = 1; i <= 4; i++) {
      insertHoldings(i, "[\"" + CODE_1 + "\"]");
    }
    var old = job();
    get(new AsyncMigrationJobRepository(getContext(), okapiHeaders()).save(old.getId(), old));
    sql("INSERT INTO %s.async_background_migration_state (name, status, job_id, last_processed_id, processed_count) "
      + "VALUES ('" + NAME + "', 'STARTED', '" + old.getId() + "', '" + holdingsId(2) + "', 2)");
    var job = submit(runner(), request(true, false));
    assertThat(job.getId().equals(old.getId()), is(false));
    awaitState("COMPLETED");
    awaitJobCompleted(job);
    assertThat(asyncMigration.getMigrationJob(old.getId()).getJobStatus(), is(CANCELLED));
    assertThat(stateRow().getUUID("job_id").toString(), is(job.getId()));
    assertThat(joinCount(), is(2L));
    assertThat(stateLong("processed_count"), is(4L));
  }

  @Test
  public void holdingsUpdateDuringChunkDoesNotLeaveStaleRows() {
    insertHoldings(1, "[\"" + CODE_1 + "\"]");
    sql("DELETE FROM %s.holdings_record_statistical_code");
    var locked = new CompletableFuture<Void>();
    var tx = holdRowLock("UPDATE %s.holdings_record SET jsonb = jsonb_set(jsonb, '{statisticalCodeIds}', '[\""
      + CODE_2 + "\"]') WHERE id = '" + holdingsId(1) + "'", locked);
    get(locked);
    get(runner().submit(request(false, false), context()));
    get(tx);
    awaitState("COMPLETED");
    assertThat(staleRows(), is(0L));
    assertThat(joinCount(), is(1L));
  }

  @Test
  public void restartResetsCounters() {
    insertHoldings(1, "[\"" + CODE_1 + "\"]");
    insertHoldings(2, "[\"" + CODE_1 + "\"]");
    sql("INSERT INTO %s.async_background_migration_state (name, status, last_processed_id, processed_count, "
      + "inserted_count, skipped_count) VALUES ('" + NAME + "', 'COMPLETED', '" + holdingsId(2)
      + "', 50, 40, 10)");
    submit(runner(), request(false, true));
    await().atMost(20, SECONDS).until(() -> joinCount() == 2L);
    awaitState("COMPLETED");
    assertThat(stateLong("processed_count"), is(2L));
    assertThat(stateLong("inserted_count"), is(2L));
    assertThat(stateLong("skipped_count"), is(0L));
  }

  @Test
  public void parallelPostsCreateExactlyOneJob() {
    for (int i = 1; i <= 5; i++) {
      insertHoldings(i, "[\"" + CODE_1 + "\"]");
    }
    var runner = runner();
    sql("DELETE FROM %s.holdings_record_statistical_code");
    var jobsBefore = jobCount();
    var first = runner.submit(request(false, false), context()).toCompletionStage().toCompletableFuture();
    var second = runner.submit(request(false, false), context()).toCompletionStage().toCompletableFuture();
    get(CompletableFuture.allOf(first, second));
    assertThat(jobCount(), is(jobsBefore + 1));
    assertThat(first.join().getId(), is(second.join().getId()));
    awaitState("COMPLETED");
    assertThat(joinCount(), is(5L));
  }

  @Test
  public void cancelLeadsToCancelledInBothTables() {
    for (int i = 1; i <= 10; i++) {
      insertHoldings(i, "[\"" + CODE_1 + "\"]");
    }
    var slow = new StateTableMigrationJobRunner(HOLDINGS_STATISTICAL_CODES_CONFIG,
      new BackgroundMigrationSettings(1, 4, 400, 0));
    var job = submit(slow, request(false, false));
    asyncMigration.cancelMigrationJob(job.getId());
    await().atMost(20, SECONDS).until(() -> asyncMigration.getMigrationJob(job.getId()).getJobStatus() == CANCELLED);
    awaitState("CANCELLED");
  }

  @Test
  public void instanceAndHoldingsMigrationsRunInParallel() {
    for (int i = 1; i <= 5; i++) {
      insertHoldings(i, "[\"" + CODE_1 + "\"]");
    }
    sql("UPDATE %s.instance SET jsonb = jsonb || '{\"statisticalCodeIds\":[\"" + CODE_2 + "\"]}'::jsonb "
      + "WHERE id = '" + PARENT_INSTANCE_ID + "'");
    sql("DELETE FROM %s.async_background_migration_state WHERE name = '" + INSTANCE_NAME + "'");
    sql("DELETE FROM %s.instance_statistical_code");
    sql("DELETE FROM %s.holdings_record_statistical_code");
    var holdingsRunner = runner();
    var instanceRunner = new StateTableMigrationJobRunner(INSTANCE_STATISTICAL_CODES_CONFIG,
      new BackgroundMigrationSettings(2, 4, 1, 0));
    var instanceRequest = new AsyncMigrationJobRequest().withMigrations(List.of(INSTANCE_NAME))
      .withResume(false).withRestart(false);
    var holdingsFuture = holdingsRunner.submit(request(false, false), context());
    var instanceFuture = instanceRunner.submit(instanceRequest, context());
    get(CompletableFuture.allOf(holdingsFuture.toCompletionStage().toCompletableFuture(),
      instanceFuture.toCompletionStage().toCompletableFuture()));
    awaitState("COMPLETED");
    await().atMost(20, SECONDS).until(() -> "COMPLETED".equals(stateString(INSTANCE_NAME, "status")));
    assertThat(joinCount(), is(5L));
    assertThat(sql("SELECT count(*) AS c FROM %s.instance_statistical_code WHERE instance_id = '"
      + PARENT_INSTANCE_ID + "'").iterator().next().getLong("c"), is(1L));
  }

  private AsyncMigrationJobRequest request(boolean resume, boolean restart) {
    return new AsyncMigrationJobRequest().withMigrations(List.of(NAME)).withResume(resume).withRestart(restart);
  }

  private StateTableMigrationJobRunner runner() {
    return new StateTableMigrationJobRunner(HOLDINGS_STATISTICAL_CODES_CONFIG,
      new BackgroundMigrationSettings(2, 4, 1, 0));
  }

  private AsyncMigrationJob submit(StateTableMigrationJobRunner runner, AsyncMigrationJobRequest request) {
    sql("DELETE FROM %s.holdings_record_statistical_code");
    return get(runner.submit(request, context()));
  }

  private AsyncMigrationContext context() {
    return new AsyncMigrationContext(getContext(), okapiHeaders(), pg);
  }

  private static AsyncMigrationJob job() {
    return new AsyncMigrationJob()
      .withJobStatus(IN_PROGRESS)
      .withId(UUID.randomUUID().toString())
      .withMigrations(List.of(NAME))
      .withSubmittedDate(new Date());
  }

  private String holdingsId(int n) {
    return String.format("00000000-0000-4000-9000-%012d", n);
  }

  private void insertHoldings(int n, String codesJson) {
    var id = holdingsId(n);
    sql("INSERT INTO %s.holdings_record (id, jsonb, instanceid) VALUES ('" + id + "', "
      + "'{\"id\":\"" + id + "\",\"instanceId\":\"" + PARENT_INSTANCE_ID + "\",\"statisticalCodeIds\":"
      + codesJson + "}'::jsonb, '" + PARENT_INSTANCE_ID + "')");
  }

  private void updateCodes(int n, String codesJson) {
    sql("UPDATE %s.holdings_record SET jsonb = jsonb_set(jsonb, '{statisticalCodeIds}', '" + codesJson
      + "'::jsonb) WHERE id = '" + holdingsId(n) + "'");
  }

  private void awaitJobCompleted(AsyncMigrationJob job) {
    await().atMost(20, SECONDS).until(() -> asyncMigration.getMigrationJob(job.getId()).getJobStatus() == COMPLETED);
  }

  private void awaitState(String status) {
    await().atMost(20, SECONDS).until(() -> status.equals(stateString(NAME, "status")));
  }

  private String stateString(String name, String column) {
    var row = stateRow(name);
    return row == null ? null : row.getString(column);
  }

  private long stateLong(String column) {
    return stateRow().getLong(column);
  }

  private Row stateRow() {
    return stateRow(NAME);
  }

  private Row stateRow(String name) {
    var rows = sql("SELECT * FROM %s.async_background_migration_state WHERE name = '" + name + "'");
    return rows.rowCount() == 0 ? null : rows.iterator().next();
  }

  private long instanceStateCount() {
    return sql("SELECT count(*) AS c FROM %s.async_background_migration_state WHERE name = '" + INSTANCE_NAME + "'")
      .iterator().next().getLong("c");
  }

  private long staleRows() {
    return sql("SELECT count(*) AS c FROM %1$s.holdings_record_statistical_code hsc "
      + "LEFT JOIN %1$s.holdings_record h ON h.id = hsc.holdings_record_id "
      + "WHERE h.id IS NULL OR NOT (h.jsonb->'statisticalCodeIds' ? hsc.statistical_code_id::text)")
      .iterator().next().getLong("c");
  }

  /**
   * Runs the statement in a transaction that stays open for a while, so a migration chunk that reads the
   * locked row has to wait for the commit.
   */
  private Future<Void> holdRowLock(String template, CompletableFuture<Void> locked) {
    var statement = String.format(template, schema);
    return pg.withTrans(conn -> conn.execute(statement).compose(notUsed -> {
      locked.complete(null);
      Promise<Void> promise = Promise.promise();
      getVertx().setTimer(1500, id -> promise.complete());
      return promise.future();
    }));
  }

  private long joinCount() {
    return sql("SELECT count(*) AS c FROM %s.holdings_record_statistical_code").iterator().next().getLong("c");
  }

  private long instanceJoinCount() {
    return sql("SELECT count(*) AS c FROM %s.instance_statistical_code").iterator().next().getLong("c");
  }

  private long jobCount() {
    return sql("SELECT count(*) AS c FROM %s.async_migration_job").iterator().next().getLong("c");
  }

  private RowSet<Row> sql(String template) {
    return get(pg.execute(String.format(template, schema)));
  }

  private static Map<String, String> okapiHeaders() {
    return new CaseInsensitiveMap<>(Map.of(TENANT.toLowerCase(), TENANT_ID));
  }

  private static Context getContext() {
    return getVertx().getOrCreateContext();
  }
}
