package org.folio.rest.api;

import static io.vertx.core.Future.succeededFuture;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.folio.okapi.common.XOkapiHeaders.TENANT;
import static org.folio.rest.jaxrs.model.AsyncMigrationJob.JobStatus.CANCELLED;
import static org.folio.rest.jaxrs.model.AsyncMigrationJob.JobStatus.COMPLETED;
import static org.folio.rest.jaxrs.model.AsyncMigrationJob.JobStatus.IN_PROGRESS;
import static org.folio.rest.persist.PgUtil.postgresClient;
import static org.folio.rest.support.http.InterfaceUrls.holdingsStorageUrl;
import static org.folio.rest.support.http.InterfaceUrls.instancesStorageUrl;
import static org.folio.rest.support.http.InterfaceUrls.itemsStorageUrl;
import static org.folio.services.migration.MigrationName.ITEM_DATA_MIGRATION;
import static org.folio.services.migration.MigrationName.ITEM_SHELVING_ORDER_MIGRATION;
import static org.folio.utility.ModuleUtility.getVertx;
import static org.folio.utility.RestUtility.TENANT_ID;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowIterator;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.RowStream;
import io.vertx.sqlclient.Tuple;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.IntStream;
import junitparams.JUnitParamsRunner;
import lombok.SneakyThrows;
import org.apache.commons.collections4.map.CaseInsensitiveMap;
import org.folio.persist.AsyncMigrationJobRepository;
import org.folio.rest.jaxrs.model.AsyncMigrationJob;
import org.folio.rest.jaxrs.model.AsyncMigrationJobCollection;
import org.folio.rest.jaxrs.model.AsyncMigrationJobCounts;
import org.folio.rest.jaxrs.model.AsyncMigrationJobRequest;
import org.folio.rest.jaxrs.model.AsyncMigrations;
import org.folio.rest.jaxrs.model.EffectiveCallNumberComponents;
import org.folio.rest.persist.Conn;
import org.folio.rest.persist.PostgresClient;
import org.folio.rest.support.builders.StatisticalCodeBuilder;
import org.folio.rest.support.sql.TestRowStream;
import org.folio.services.migration.MigrationName;
import org.folio.services.migration.async.AsyncMigrationContext;
import org.folio.services.migration.async.ItemDataMigrationJobRunner;
import org.folio.services.migration.async.ReferenceIdsCache;
import org.folio.services.migration.async.ShelvingOrderMigrationJobRunner;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(JUnitParamsRunner.class)
public class AsyncMigrationTest extends TestBaseWithInventoryUtil {

  private final AsyncMigrationJobRepository repository = getRepository();

  @SneakyThrows
  @Before
  public void beforeEach() {
    ReferenceIdsCache.clear();
    StorageTestSuite.deleteAll(itemsStorageUrl(""));
    StorageTestSuite.deleteAll(holdingsStorageUrl(""));
    StorageTestSuite.deleteAll(instancesStorageUrl(""));
  }

  @Test
  public void canMigrateItemsForShelvingOrder() {
    testMigration(ITEM_SHELVING_ORDER_MIGRATION, 101);
  }

  @Test
  public void canMigrateItemsForPopulateOrders() {
    testMigration(ITEM_DATA_MIGRATION, 1);
  }

  @Test
  public void canMigrateItemsWithInvalidStatisticalCodesAndCallNumberTypes() {
    var data = prepareCorruptedItems();
    var schema = TENANT_ID + "_mod_inventory_storage";
    var pgClient = getPostgresClient();

    var migrationJob = asyncMigration.postMigrationJob(new AsyncMigrationJobRequest()
      .withMigrations(List.of(ITEM_DATA_MIGRATION.getValue())));
    await().atMost(25, SECONDS).until(() -> asyncMigration.getMigrationJob(migrationJob.getId())
      .getJobStatus() == AsyncMigrationJob.JobStatus.COMPLETED);

    var resultA = dbItem(pgClient, schema, data.itemA());
    var resultB = dbItem(pgClient, schema, data.itemB());
    var resultC = dbItem(pgClient, schema, data.itemC());

    assertThat(resultB.getInteger("order"), is(1));
    assertThat(resultC.getInteger("order"), is(2));
    assertThat(resultA.getInteger("order"), is(3));
    assertThat(resultA.getJsonArray("statisticalCodeIds"), is(new JsonArray().add(data.upperCode())));
    assertThat(resultB.getJsonArray("statisticalCodeIds"), is(new JsonArray().add(data.validCode().toString())));
    assertThat(resultA.getString("itemLevelCallNumberTypeId"), is(data.validType().toString().toUpperCase()));
    assertTrue(resultB.containsKey("itemLevelCallNumberTypeId"));
    assertThat(resultB.getJsonObject("effectiveCallNumberComponents").getString("typeId"),
      is(data.validType().toString()));
    assertFalse(resultC.encode().contains(data.unknownType().toString()));
    assertFalse(resultA.encode().contains(data.unknownCode().toString()));

    assertThat(statisticalCodeLinks(pgClient, schema), containsInAnyOrder(data.itemA() + ":" + data.validCode(),
      data.itemB() + ":" + data.validCode()));
  }

  @Test
  public void canMigrateItemsWithNullStatisticalCodeIdsInItemAndInstance() {
    var schema = TENANT_ID + "_mod_inventory_storage";
    var holdingsRecordId = createInstanceAndHolding(MAIN_LIBRARY_LOCATION_ID);
    var itemId = createItem(holdingsRecordId, "null-codes-barcode");
    writeCorruptedItems(schema, itemJson(itemId).putNull("statisticalCodeIds"));
    writeNullStatisticalCodeIdsToInstance(schema, holdingsRecordId);

    var migrationJob = asyncMigration.postMigrationJob(new AsyncMigrationJobRequest()
      .withMigrations(List.of(ITEM_DATA_MIGRATION.getValue())));
    await().atMost(25, SECONDS).until(() -> asyncMigration.getMigrationJob(migrationJob.getId())
      .getJobStatus() == AsyncMigrationJob.JobStatus.COMPLETED);

    var item = dbItem(getPostgresClient(), schema, itemId);
    assertThat(item.getInteger("order"), is(1));
    assertThat(item.getJsonArray("statisticalCodeIds"), is(new JsonArray()));
  }

  @Test
  public void canMigrateItemsOfInstanceWithInvalidStatisticalCodes() {
    var schema = TENANT_ID + "_mod_inventory_storage";
    var holdingsRecordId = createInstanceAndHolding(MAIN_LIBRARY_LOCATION_ID);
    var itemId = createItem(holdingsRecordId, "invalid-instance-codes-barcode");
    // every item update also updates the instance, whose trigger fails on these values
    writeInstanceStatisticalCodeIds(schema, holdingsRecordId,
      "[\"not-a-uuid\", \"" + UUID.randomUUID() + "\"]");

    var migrationJob = asyncMigration.postMigrationJob(new AsyncMigrationJobRequest()
      .withMigrations(List.of(ITEM_DATA_MIGRATION.getValue())));
    await().atMost(25, SECONDS).until(() -> asyncMigration.getMigrationJob(migrationJob.getId())
      .getJobStatus() == AsyncMigrationJob.JobStatus.COMPLETED);

    assertThat(dbItem(getPostgresClient(), schema, itemId).getInteger("order"), is(1));
    var instanceCodes = runSql(getPostgresClient(), "SELECT jsonb->'statisticalCodeIds' AS codes FROM " + schema
      + ".instance WHERE id = (SELECT instanceid FROM " + schema + ".holdings_record WHERE id = '"
      + holdingsRecordId + "')").iterator().next().getValue("codes");
    assertThat(instanceCodes, is(new JsonArray()));
  }

  private List<String> statisticalCodeLinks(PostgresClient pgClient, String schema) {
    var pairs = new ArrayList<String>();
    runSql(pgClient, "SELECT item_id::text, statistical_code_id::text FROM " + schema + ".item_statistical_code")
      .forEach(row -> pairs.add(row.getString(0) + ":" + row.getString(1)));
    return pairs;
  }

  @Test
  public void canGetAvailableMigrations() {
    AsyncMigrations migrations = asyncMigration.getMigrations();
    assertNotNull(migrations);
    assertEquals(Integer.valueOf(4), migrations.getTotalRecords());
    assertThat(migrations.getAsyncMigrations().stream().flatMap(m -> m.getMigrations().stream()).toList(),
      containsInAnyOrder(ITEM_DATA_MIGRATION.getValue(), ITEM_SHELVING_ORDER_MIGRATION.getValue(),
        MigrationName.INSTANCE_STATISTICAL_CODES.getValue(), MigrationName.HOLDINGS_STATISTICAL_CODES.getValue()));
    assertFalse(migrations.getAsyncMigrations().stream().flatMap(m -> m.getMigrations().stream())
      .anyMatch("itemOrderMigration"::equals));
  }

  @Test
  public void canGetAllAvailableMigrationJobs() {
    asyncMigration.postMigrationJob(new AsyncMigrationJobRequest()
      .withMigrations(List.of(ITEM_SHELVING_ORDER_MIGRATION.getValue())));
    AsyncMigrationJobCollection migrations = asyncMigration.getAllMigrationJobs();
    assertNotNull(migrations);
    assertFalse(migrations.getJobs().isEmpty());
  }

  @Test
  public void canCancelMigration() {
    final var migrationJob = migrationJob();
    var postgresClient = mockPublishingTransaction(5_000_000);

    get(repository.save(migrationJob.getId(), migrationJob).toCompletionStage()
      .toCompletableFuture());
    var amc = new AsyncMigrationContext(getContext(), okapiHeaders(), postgresClient);
    jobRunner().startAsyncMigration(migrationJob,
      new AsyncMigrationContext(amc, ITEM_SHELVING_ORDER_MIGRATION.getValue()));

    await().atMost(60, SECONDS).until(() -> asyncMigration.getMigrationJob(migrationJob.getId())
      .getPublished().stream().mapToInt(AsyncMigrationJobCounts::getCount).sum() >= 1000);
    asyncMigration.cancelMigrationJob(migrationJob.getId());

    await().until(() -> asyncMigration.getMigrationJob(migrationJob.getId())
                          .getJobStatus() == CANCELLED);

    var job = asyncMigration.getMigrationJob(migrationJob.getId());

    assertThat(job.getJobStatus(), is(CANCELLED));
    assertThat(job.getPublished().getFirst().getCount(), greaterThanOrEqualTo(1000));
    assertThat(job.getTotal().getFirst().getCount(), is(5_000_000));
    assertThat(job.getFinishedDate(), notNullValue());
  }

  @Test
  public void canProcessMessagesOfJobCompletedBeforeItsLastRecords() {
    final var data = prepareCorruptedItems();
    final var schema = TENANT_ID + "_mod_inventory_storage";
    var pgClient = getPostgresClient();
    // records delivered again were counted, so the job got "Completed" while its messages are still in Kafka
    var migrationJob = new AsyncMigrationJob()
      .withId(UUID.randomUUID().toString())
      .withJobStatus(COMPLETED)
      .withMigrations(List.of(ITEM_DATA_MIGRATION.getValue()))
      .withTotal(counts(ITEM_DATA_MIGRATION, 1))
      .withProcessed(counts(ITEM_DATA_MIGRATION, 1))
      .withSubmittedDate(new Date())
      .withFinishedDate(new Date());
    get(repository.save(migrationJob.getId(), migrationJob).toCompletionStage().toCompletableFuture());

    var amc = new AsyncMigrationContext(getContext(), okapiHeaders(), pgClient);
    new ItemDataMigrationJobRunner().startAsyncMigration(migrationJob,
      new AsyncMigrationContext(amc, ITEM_DATA_MIGRATION.getValue()));

    await().atMost(25, SECONDS).until(() -> processedCount(migrationJob.getId()) > 1);

    var job = asyncMigration.getMigrationJob(migrationJob.getId());
    assertThat(job.getJobStatus(), is(COMPLETED));
    assertThat(dbItem(pgClient, schema, data.itemA()).getJsonArray("statisticalCodeIds"),
      is(new JsonArray().add(data.upperCode())));
    assertThat(statisticalCodeLinks(pgClient, schema), containsInAnyOrder(data.itemA() + ":" + data.validCode(),
      data.itemB() + ":" + data.validCode()));
  }

  private int processedCount(String jobId) {
    return asyncMigration.getMigrationJob(jobId).getProcessed().stream()
      .mapToInt(AsyncMigrationJobCounts::getCount).sum();
  }

  private static List<AsyncMigrationJobCounts> counts(MigrationName migration, int count) {
    var counts = new ArrayList<AsyncMigrationJobCounts>();
    counts.add(new AsyncMigrationJobCounts().withMigrationName(migration.getValue()).withCount(count));
    return counts;
  }

  /**
   * PostgresClient whose publishing transaction streams the given number of generated rows.
   */
  private PostgresClient mockPublishingTransaction(int numberOfRecords) {
    var rowStream = new TestRowStream(numberOfRecords);
    var postgresClient = spy(getPostgresClient());
    var connection = mock(Conn.class);
    when(postgresClient.withTrans(any()))
      .thenAnswer(invocation -> invocation.<Function<Conn, Future<Object>>>getArgument(0)
        .apply(connection));
    when(connection.selectStream(anyString(), any(Tuple.class), any())).thenAnswer(invocation -> {
      invocation.<Handler<RowStream<Row>>>getArgument(2).handle(rowStream);
      return succeededFuture();
    });
    // SET TRANSACTION and the count query
    var countRows = singleRowSet(row -> when(row.getLong(0)).thenReturn((long) numberOfRecords));
    when(connection.execute(anyString())).thenReturn(succeededFuture(countRows));
    // the advisory lock
    var lockRows = singleRowSet(row -> when(row.getBoolean("locked")).thenReturn(true));
    when(connection.execute(anyString(), any(Tuple.class))).thenReturn(succeededFuture(lockRows));
    return postgresClient;
  }

  @SuppressWarnings("unchecked")
  private static RowSet<Row> singleRowSet(java.util.function.Consumer<Row> rowSetup) {
    var row = mock(Row.class);
    rowSetup.accept(row);
    var iterator = mock(RowIterator.class);
    when(iterator.hasNext()).thenReturn(true, false);
    when(iterator.next()).thenReturn(row);
    var rowSet = mock(RowSet.class);
    when(rowSet.iterator()).thenReturn(iterator);
    return rowSet;
  }

  private void testMigration(MigrationName migration, int expectedCount) {
    var numberOfRecords = 101;

    var holdingsRecordId = createInstanceAndHolding(MAIN_LIBRARY_LOCATION_ID);

    IntStream.range(0, numberOfRecords).parallel().forEach(v ->
      itemsClient.create(pojo2JsonObject(buildItem(holdingsRecordId, ONLINE_LOCATION_ID, ANNEX_LIBRARY_LOCATION_ID)
        .withItemLevelCallNumber("K1 .M44")
        .withEffectiveCallNumberComponents(new EffectiveCallNumberComponents().withCallNumber("K1 .M44")))));

    var migrationJob = asyncMigration.postMigrationJob(new AsyncMigrationJobRequest()
      .withMigrations(List.of(migration.getValue())));

    await().atMost(25, SECONDS).until(() -> asyncMigration.getMigrationJob(migrationJob.getId())
                                              .getJobStatus() == AsyncMigrationJob.JobStatus.COMPLETED);

    var job = asyncMigration.getMigrationJob(migrationJob.getId());

    assertThat(job.getPublished().stream().map(AsyncMigrationJobCounts::getCount)
      .mapToInt(Integer::intValue).sum(), is(expectedCount));
    assertThat(job.getProcessed().stream().map(AsyncMigrationJobCounts::getCount)
      .mapToInt(Integer::intValue).sum(), is(expectedCount));
    assertThat(job.getJobStatus(), is(AsyncMigrationJob.JobStatus.COMPLETED));
    assertThat(job.getSubmittedDate(), notNullValue());

    StorageTestSuite.deleteAll(itemsStorageUrl(""));
    StorageTestSuite.deleteAll(holdingsStorageUrl(""));
    StorageTestSuite.deleteAll(instancesStorageUrl(""));
  }

  private CorruptedData prepareCorruptedItems() {
    var validCode = UUID.fromString(statisticalCodeFixture.createSerialManagementCode(new StatisticalCodeBuilder()
      .withCode("migcode" + UUID.randomUUID()).withName("Migration code " + UUID.randomUUID())).getJson()
      .getString("id"));
    var validType = callNumberTypesClient.create(new JsonObject()
      .put("name", "Migration type " + UUID.randomUUID()).put("source", "local")).getId();
    var holdingsRecordId = createInstanceAndHolding(MAIN_LIBRARY_LOCATION_ID);
    var data = new CorruptedData(validCode, validType, UUID.randomUUID(), UUID.randomUUID(),
      createItem(holdingsRecordId, "c-barcode"), createItem(holdingsRecordId, "A-barcode"),
      createItem(holdingsRecordId, "b-barcode"), validCode.toString().toUpperCase());

    var jsonA = itemJson(data.itemA())
      .put("statisticalCodeIds", new JsonArray().add(data.unknownCode().toString()).add(data.upperCode())
        .add(validCode.toString()).add(5))
      .put("itemLevelCallNumberTypeId", validType.toString().toUpperCase())
      .put("effectiveCallNumberComponents", new JsonObject().put("typeId", ""));
    var jsonB = itemJson(data.itemB())
      .put("statisticalCodeIds", new JsonArray().add(validCode.toString()))
      .putNull("itemLevelCallNumberTypeId")
      .put("effectiveCallNumberComponents", new JsonObject().put("typeId", validType.toString())
        .put("callNumber", "K1"));
    var jsonC = itemJson(data.itemC())
      .put("effectiveCallNumberComponents", new JsonObject().put("typeId", data.unknownType().toString()));
    writeCorruptedItems(TENANT_ID + "_mod_inventory_storage", jsonA, jsonB, jsonC);
    return data;
  }

  private void writeCorruptedItems(String schema, JsonObject... items) {
    // admin client: ALTER TABLE ... DISABLE TRIGGER requires the table owner or a superuser
    var pgClient = PostgresClient.getInstance(getVertx());
    runSql(pgClient, "ALTER TABLE " + schema + ".item DISABLE TRIGGER USER");
    try {
      for (var json : items) {
        runSql(pgClient, "UPDATE " + schema + ".item SET jsonb = '" + json.encode() + "'::jsonb WHERE id = '"
          + json.getString("id") + "'");
      }
      runSql(pgClient, "DELETE FROM " + schema + ".item_statistical_code");
    } finally {
      runSql(pgClient, "ALTER TABLE " + schema + ".item ENABLE TRIGGER USER");
    }
  }

  private void writeInstanceStatisticalCodeIds(String schema, UUID holdingsRecordId, String codesJson) {
    // admin client: ALTER TABLE ... DISABLE TRIGGER requires the table owner or a superuser
    var pgClient = PostgresClient.getInstance(getVertx());
    runSql(pgClient, "ALTER TABLE " + schema + ".instance DISABLE TRIGGER USER");
    try {
      runSql(pgClient, "UPDATE " + schema + ".instance "
        + "SET jsonb = jsonb_set(jsonb, '{statisticalCodeIds}', '" + codesJson + "'::jsonb) "
        + "WHERE id = (SELECT instanceid FROM " + schema + ".holdings_record WHERE id = '" + holdingsRecordId + "')");
    } finally {
      runSql(pgClient, "ALTER TABLE " + schema + ".instance ENABLE TRIGGER USER");
    }
  }

  private void writeNullStatisticalCodeIdsToInstance(String schema, UUID holdingsRecordId) {
    // admin client: ALTER TABLE ... DISABLE TRIGGER requires the table owner or a superuser
    var pgClient = PostgresClient.getInstance(getVertx());
    runSql(pgClient, "ALTER TABLE " + schema + ".instance DISABLE TRIGGER USER");
    try {
      runSql(pgClient, "UPDATE " + schema + ".instance "
        + "SET jsonb = jsonb || '{\"statisticalCodeIds\": null}'::jsonb "
        + "WHERE id = (SELECT instanceid FROM " + schema + ".holdings_record WHERE id = '" + holdingsRecordId + "')");
    } finally {
      runSql(pgClient, "ALTER TABLE " + schema + ".instance ENABLE TRIGGER USER");
    }
  }

  private static RowSet<Row> runSql(PostgresClient pgClient, String sql) {
    return get(pgClient.execute(sql).toCompletionStage().toCompletableFuture());
  }

  private UUID createItem(UUID holdingsRecordId, String barcode) {
    return itemsClient.create(pojo2JsonObject(buildItem(holdingsRecordId, ONLINE_LOCATION_ID,
      ANNEX_LIBRARY_LOCATION_ID).withBarcode(barcode))).getId();
  }

  private JsonObject itemJson(UUID itemId) {
    var json = itemsClient.getById(itemId).getJson();
    json.remove("order");
    return json;
  }

  private JsonObject dbItem(PostgresClient pgClient, String schema, UUID itemId) {
    var rows = runSql(pgClient, "SELECT jsonb FROM " + schema + ".item WHERE id = '" + itemId + "'");
    return rows.iterator().next().getJsonObject("jsonb");
  }

  private static Map<String, String> okapiHeaders() {
    return new CaseInsensitiveMap<>(Map.of(TENANT.toLowerCase(), TENANT_ID));
  }

  private static Context getContext() {
    return getVertx().getOrCreateContext();
  }

  private static AsyncMigrationJob migrationJob() {
    return new AsyncMigrationJob()
      .withJobStatus(IN_PROGRESS)
      .withId(UUID.randomUUID().toString())
      .withMigrations(Collections.singletonList(ITEM_SHELVING_ORDER_MIGRATION.getValue()))
      .withSubmittedDate(new Date());
  }

  private PostgresClient getPostgresClient() {
    return postgresClient(getContext(), okapiHeaders());
  }

  private ShelvingOrderMigrationJobRunner jobRunner() {
    return new ShelvingOrderMigrationJobRunner();
  }

  private AsyncMigrationJobRepository getRepository() {
    return new AsyncMigrationJobRepository(getContext(), okapiHeaders());
  }

  private record CorruptedData(UUID validCode, UUID validType, UUID unknownCode, UUID unknownType,
                               UUID itemA, UUID itemB, UUID itemC, String upperCode) { }
}
