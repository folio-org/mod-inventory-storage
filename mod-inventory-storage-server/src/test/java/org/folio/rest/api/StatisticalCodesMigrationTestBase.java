package org.folio.rest.api;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.folio.okapi.common.XOkapiHeaders.TENANT;
import static org.folio.rest.jaxrs.model.AsyncMigrationJob.JobStatus.CANCELLED;
import static org.folio.rest.jaxrs.model.AsyncMigrationJob.JobStatus.COMPLETED;
import static org.folio.rest.jaxrs.model.AsyncMigrationJob.JobStatus.IDS_PUBLISHED;
import static org.folio.rest.persist.PgUtil.postgresClient;
import static org.folio.utility.ModuleUtility.getVertx;
import static org.folio.utility.RestUtility.TENANT_ID;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;

import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.json.JsonArray;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.apache.commons.collections4.map.CaseInsensitiveMap;
import org.folio.persist.AsyncMigrationJobRepository;
import org.folio.rest.jaxrs.model.AsyncMigrationJob;
import org.folio.rest.jaxrs.model.AsyncMigrationJobCounts;
import org.folio.rest.jaxrs.model.AsyncMigrationJobRequest;
import org.folio.rest.persist.PostgresClient;
import org.folio.services.migration.async.ReferenceIdsCache;
import org.folio.services.migration.async.StatisticalCodesMigrationConfig;
import org.folio.services.migration.async.StatisticalCodesMigrationService;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * Tests of a statistical code migration, run through Kafka with POST /inventory-storage/migrations/jobs.
 */
public abstract class StatisticalCodesMigrationTestBase extends TestBaseWithInventoryUtil {

  protected static final String CODE_1 = "10000000-0000-4000-8000-000000000001";
  protected static final String CODE_2 = "10000000-0000-4000-8000-000000000002";
  protected static final String CODE_3 = "10000000-0000-4000-8000-000000000003";

  protected final PostgresClient pg = postgresClient(getContext(), okapiHeaders());
  protected final String schema = pg.getSchemaName();
  private final List<String> jobIds = new ArrayList<>();

  protected abstract StatisticalCodesMigrationConfig config();

  /**
   * Id of the n-th source record.
   */
  protected abstract String recordId(int n);

  /**
   * Inserts the n-th source record with the given statisticalCodeIds JSON value.
   */
  protected abstract void insertRecord(int n, String codesJson);

  protected void setUpParents() {
  }

  protected void cleanUpParents() {
  }

  @Before
  public void setUp() {
    ReferenceIdsCache.clear();
    cleanUp();
    setUpParents();
    sql("INSERT INTO %s.statistical_code (id, jsonb) VALUES ('" + CODE_1 + "', "
      + "'{\"id\":\"" + CODE_1 + "\",\"code\":\"migtest1\",\"name\":\"migtest1\"}'::jsonb), "
      + "('" + CODE_2 + "', '{\"id\":\"" + CODE_2 + "\",\"code\":\"migtest2\",\"name\":\"migtest2\"}'::jsonb)");
  }

  @After
  public void tearDown() {
    cleanUp();
    jobIds.forEach(id -> sql("DELETE FROM %s.async_migration_job WHERE id = '" + id + "'"));
    jobIds.clear();
  }

  private void cleanUp() {
    sql("DELETE FROM %s." + config().joinTable());
    sql("DELETE FROM %s." + config().sourceTable());
    cleanUpParents();
    sql("DELETE FROM %s.statistical_code WHERE jsonb->>'code' LIKE 'migtest%%'");
  }

  @Test
  public void migrationPopulatesJoinTableAndCountsRecords() {
    for (var count : new int[] {0, 1, 5}) {
      cleanUp();
      setUpParents();
      sql("INSERT INTO %s.statistical_code (id, jsonb) VALUES ('" + CODE_1 + "', "
        + "'{\"id\":\"" + CODE_1 + "\",\"code\":\"migtest1\",\"name\":\"migtest1\"}'::jsonb)");
      for (int i = 1; i <= count; i++) {
        insertRecord(i, "[\"" + CODE_1 + "\"]");
      }
      sql("DELETE FROM %s." + config().joinTable());
      var job = runMigration(COMPLETED);
      assertThat("rows for " + count, joinCount(), is((long) count));
      assertThat(count(job.getTotal()), is(count));
      assertThat(count(job.getPublished()), is(count));
      assertThat(count(job.getProcessed()), is(count));
      assertThat(job.getFailed(), is(empty()));
    }
  }

  @Test
  public void invalidIdsAreSkippedAndCaseIsNormalised() {
    sql("INSERT INTO %s.statistical_code (id, jsonb) VALUES ('" + CODE_3 + "', "
      + "'{\"id\":\"" + CODE_3 + "\",\"code\":\"migtest3\",\"name\":\"migtest3\"}'::jsonb)");
    insertRecord(1, "[\"" + CODE_1 + "\", \"" + CODE_3 + "\"]");
    insertRecord(2, "[\"" + CODE_1 + "\"]");
    insertRecord(3, "[\"" + CODE_2.toUpperCase() + "\"]");
    insertRecord(4, "[]");
    insertRecord(5, "null");
    sql("DELETE FROM %s." + config().joinTable());
    sql("DELETE FROM %s.statistical_code WHERE id = '" + CODE_3 + "'");

    var job = runMigration(COMPLETED);

    assertThat(joinCount(), is(3L));
    // the empty array and JSON null are not published
    assertThat(count(job.getTotal()), is(3));
    assertThat(count(job.getProcessed()), is(3));
    assertThat(codes(recordId(1)), is(new JsonArray().add(CODE_1)));
    assertThat(codes(recordId(3)), is(new JsonArray().add(CODE_2.toUpperCase())));
    assertThat(codes(recordId(5)), is(nullValue()));
  }

  @Test
  public void invalidValuesAreRemovedFromJson() {
    insertRecord(1, "[\"" + CODE_1 + "\"]");
    insertRecord(2, "[\"" + CODE_2.toUpperCase() + "\", \"" + CODE_1 + "\"]");
    setCodesWithoutTriggers(config().sourceTable(), recordId(1), "[\"" + CODE_1 + "\", \"not-a-uuid\", 5, null, \"\", "
      + "\"" + CODE_3 + "\", \"" + CODE_1.toUpperCase() + "\", {\"id\": \"" + CODE_2 + "\"}]");
    final var unchanged = rowVersion(recordId(2));
    sql("DELETE FROM %s." + config().joinTable());

    final var job = runMigration(COMPLETED);

    assertThat(codes(recordId(1)), is(new JsonArray().add(CODE_1)));
    assertThat(codes(recordId(2)), is(new JsonArray().add(CODE_2.toUpperCase()).add(CODE_1)));
    assertThat("a valid record is not rewritten", rowVersion(recordId(2)), is(unchanged));
    assertThat(joinCount(), is(3L));
    assertThat(job.getFailed(), is(empty()));
  }

  @Test
  public void recordWithNilUuidIsMigrated() {
    insertRecord(0, "[\"" + CODE_1 + "\"]");
    sql("DELETE FROM %s." + config().joinTable());
    runMigration(COMPLETED);
    assertThat(joinCount(), is(1L));
  }

  @Test
  public void existingRowsAreKept() {
    insertRecord(1, "[\"" + CODE_1 + "\", \"" + CODE_2 + "\"]");
    assertThat(joinCount(), is(2L));
    runMigration(COMPLETED);
    assertThat(joinCount(), is(2L));
  }

  @Test
  public void serviceCountsFailedRecords() {
    insertRecord(1, "[\"" + CODE_1 + "\"]");
    sql("DELETE FROM %s." + config().joinTable());
    var service = new StatisticalCodesMigrationService(config(), pg, getVertx(), 2);

    var result = get(service.runMigrationForIds(Set.of(recordId(1), recordId(2), "not-a-uuid")));

    assertThat(result.processed(), is(2));
    assertThat(result.failed(), is(1));
    assertThat(result.failures().keySet(), is(Set.of("not-a-uuid")));
    assertThat(joinCount(), is(1L));
  }

  @Test
  public void updateDuringMigrationDoesNotLeaveStaleRows() {
    insertRecord(1, "[\"" + CODE_1 + "\"]");
    sql("DELETE FROM %s." + config().joinTable());
    var locked = new CompletableFuture<Void>();
    var tx = holdRowLock("UPDATE %s." + config().sourceTable()
      + " SET jsonb = jsonb_set(jsonb, '{statisticalCodeIds}', '[\"" + CODE_2 + "\"]') WHERE id = '"
      + recordId(1) + "'", locked);
    get(locked);
    var service = new StatisticalCodesMigrationService(config(), pg, getVertx(), 1);

    var result = get(service.runMigrationForIds(Set.of(recordId(1))));
    get(tx);

    assertThat(result.processed(), is(1));
    assertThat(staleRows(), is(0L));
    assertThat(joinCount(), is(1L));
  }

  @Test
  public void nullStatisticalCodeIdsAreSkippedByTrigger() {
    insertRecord(1, "null");
    assertThat(joinCount(), is(0L));
    updateCodes(1, "[\"" + CODE_1 + "\", \"" + CODE_2 + "\"]");
    assertThat(joinCount(), is(2L));
    updateCodes(1, "null");
    assertThat(joinCount(), is(0L));
  }

  @Test
  public void duplicateStatisticalCodeIdsAreSkippedByTrigger() {
    var code = "a0000000-0000-4000-8000-00000000000a";
    sql("INSERT INTO %s.statistical_code (id, jsonb) VALUES ('" + code + "', "
      + "'{\"id\":\"" + code + "\",\"code\":\"migtestA\",\"name\":\"migtestA\"}'::jsonb)");
    var codes = "[\"" + code + "\", \"" + CODE_1 + "\", \"" + code + "\", \"" + code.toUpperCase() + "\"]";
    insertRecord(1, codes);
    assertThat(joinCount(), is(2L));
    updateCodes(1, codes);
    assertThat(joinCount(), is(2L));
  }

  @Test
  public void cancelAfterPublishingCancelsAtOnce() {
    var job = new AsyncMigrationJob()
      .withId(UUID.randomUUID().toString())
      .withMigrations(List.of(config().migrationName()))
      .withJobStatus(IDS_PUBLISHED)
      .withSubmittedDate(new Date());
    jobIds.add(job.getId());
    get(new AsyncMigrationJobRepository(getContext(), okapiHeaders()).save(job.getId(), job));

    asyncMigration.cancelMigrationJob(job.getId());

    var cancelled = asyncMigration.getMigrationJob(job.getId());
    assertThat(cancelled.getJobStatus(), is(CANCELLED));
    assertThat(cancelled.getFinishedDate() != null, is(true));
  }

  protected AsyncMigrationJob runMigration(AsyncMigrationJob.JobStatus expectedStatus) {
    var job = asyncMigration.postMigrationJob(new AsyncMigrationJobRequest()
      .withMigrations(List.of(config().migrationName())));
    jobIds.add(job.getId());
    await().atMost(30, SECONDS)
      .until(() -> asyncMigration.getMigrationJob(job.getId()).getJobStatus() == expectedStatus);
    return asyncMigration.getMigrationJob(job.getId());
  }

  /**
   * Writes statisticalCodeIds with the user triggers disabled, so values that the triggers reject can be stored.
   */
  protected void setCodesWithoutTriggers(String table, String id, String codesJson) {
    // admin client: ALTER TABLE ... DISABLE TRIGGER requires the table owner or a superuser
    var admin = PostgresClient.getInstance(getVertx());
    get(admin.execute("ALTER TABLE " + schema + "." + table + " DISABLE TRIGGER USER"));
    try {
      get(admin.execute("UPDATE " + schema + "." + table + " SET jsonb = jsonb_set(jsonb, '{statisticalCodeIds}', '"
        + codesJson + "'::jsonb) WHERE id = '" + id + "'"));
    } finally {
      get(admin.execute("ALTER TABLE " + schema + "." + table + " ENABLE TRIGGER USER"));
    }
  }

  protected JsonArray codes(String id) {
    return codes(config().sourceTable(), id);
  }

  protected JsonArray codes(String table, String id) {
    var value = sql("SELECT jsonb->'statisticalCodeIds' AS codes FROM %s." + table + " WHERE id = '" + id + "'")
      .iterator().next().getValue("codes");
    return value instanceof JsonArray array ? array : null;
  }

  /**
   * Row version of the record; changes on every update.
   */
  private String rowVersion(String id) {
    return sql("SELECT xmin::text AS x FROM %s." + config().sourceTable() + " WHERE id = '" + id + "'")
      .iterator().next().getString("x");
  }

  protected void updateCodes(int n, String codesJson) {
    sql("UPDATE %s." + config().sourceTable() + " SET jsonb = jsonb_set(jsonb, '{statisticalCodeIds}', '"
      + codesJson + "'::jsonb) WHERE id = '" + recordId(n) + "'");
  }

  protected long joinCount() {
    return sql("SELECT count(*) AS c FROM %s." + config().joinTable()).iterator().next().getLong("c");
  }

  protected RowSet<Row> sql(String template) {
    return get(pg.execute(String.format(template, schema)));
  }

  protected static Map<String, String> okapiHeaders() {
    return new CaseInsensitiveMap<>(Map.of(TENANT.toLowerCase(), TENANT_ID));
  }

  protected static Context getContext() {
    return getVertx().getOrCreateContext();
  }

  private static int count(List<AsyncMigrationJobCounts> counts) {
    return counts.stream().mapToInt(AsyncMigrationJobCounts::getCount).sum();
  }

  private long staleRows() {
    return sql("SELECT count(*) AS c FROM %1$s." + config().joinTable() + " j "
      + "LEFT JOIN %1$s." + config().sourceTable() + " s ON s.id = j." + config().joinSourceColumn() + " "
      + "WHERE s.id IS NULL OR NOT (s.jsonb->'statisticalCodeIds' ? j.statistical_code_id::text)")
      .iterator().next().getLong("c");
  }

  /**
   * Runs the statement in a transaction that stays open for a while, so the migration that reads the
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
}
