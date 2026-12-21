package org.folio.services.migration.async;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.pgclient.PgException;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowIterator;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.Tuple;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Stream;
import org.folio.persist.ItemRepository;
import org.folio.rest.persist.Conn;
import org.folio.rest.persist.PostgresClient;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

public class ItemDataMigrationServiceTest {

  private PostgresClient postgresClient;
  private ItemRepository itemRepository;
  private ItemDataMigrationService migrationService;
  private Vertx vertx;
  private Set<String> statisticalCodes = Set.of();
  private Set<String> callNumberTypes = Set.of();

  @Before
  public void setUp() {
    postgresClient = mock(PostgresClient.class);
    itemRepository = mock(ItemRepository.class);
    vertx = Vertx.vertx();
    migrationService = new ItemDataMigrationService(postgresClient, itemRepository, vertx, 2,
      table -> Future.succeededFuture(ReferenceIdsCache.ReferenceIds.of(
        ReferenceIdsCache.STATISTICAL_CODE_TABLE.equals(table) ? statisticalCodes : callNumberTypes)));
  }

  @After
  public void tearDown() {
    vertx.close().toCompletionStage().toCompletableFuture().join();
  }

  @Test
  public void testRunMigrationForIds() {
    Set<String> ids = Set.of("holdingsId1", "holdingsId2");
    when(postgresClient.withTrans(any())).thenReturn(Future.succeededFuture());

    var result = migrationService.runMigrationForIds(ids);

    assertTrue(result.succeeded());
    assertEquals(2, result.result().processed());
    assertEquals(0, result.result().failed());
    verify(postgresClient, times(ids.size())).withTrans(any());
  }

  @Test
  @SuppressWarnings("unchecked")
  public void testProcessItemsForHoldings() {
    var codeId = "11111111-1111-1111-1111-111111111111";
    var typeId = "22222222-2222-2222-2222-222222222222";
    var conn = mockConn(codeId, typeId);
    var item1 = new JsonObject().put("id", "i1")
      .put("statisticalCodeIds", new JsonArray().add("bad").add(codeId))
      .put("itemLevelCallNumberTypeId", "bad");
    var item2 = new JsonObject().put("id", "i2").put("itemLevelCallNumberTypeId", typeId);
    var itemRows = itemRows(item1, item2);
    when(conn.execute(anyString(), any(Tuple.class))).thenReturn(Future.succeededFuture(itemRows));
    when(conn.updateBatch(eq("item"), any(JsonArray.class))).thenReturn(Future.succeededFuture());

    var result = migrationService.runMigrationForIds(Set.of("holdingsId1"));

    assertTrue(String.valueOf(result.cause()), result.succeeded());
    assertEquals(1, result.result().processed());
    var captor = ArgumentCaptor.forClass(JsonArray.class);
    verify(conn).updateBatch(eq("item"), captor.capture());
    var updated = captor.getValue();
    assertEquals(2, updated.size());
    assertEquals(1, updated.getJsonObject(0).getInteger("order").intValue());
    assertEquals(new JsonArray().add(codeId), updated.getJsonObject(0).getJsonArray("statisticalCodeIds"));
    assertFalse(updated.getJsonObject(0).containsKey("itemLevelCallNumberTypeId"));
    assertEquals(2, updated.getJsonObject(1).getInteger("order").intValue());
    assertEquals(typeId, updated.getJsonObject(1).getString("itemLevelCallNumberTypeId"));
  }

  private Conn mockConn(String codeId, String typeId) {
    final var conn = mock(Conn.class);
    statisticalCodes = Set.of(codeId);
    callNumberTypes = Set.of(typeId);
    when(itemRepository.getFullTableName()).thenReturn("tenant_mod.item");
    when(postgresClient.withTrans(any())).thenAnswer(invocation ->
      invocation.<Function<Conn, Future<Object>>>getArgument(0).apply(conn));
    return conn;
  }

  @SuppressWarnings("unchecked")
  private static RowSet<Row> itemRows(JsonObject... items) {
    var rowSet = mock(RowSet.class);
    when(rowSet.iterator()).thenAnswer(invocation -> rowIterator(Stream.of(items)
      .map(ItemDataMigrationServiceTest::jsonRow).toList()));
    return rowSet;
  }

  private static RowIterator<Row> rowIterator(List<Row> rows) {
    var iterator = rows.iterator();
    @SuppressWarnings("unchecked")
    RowIterator<Row> rowIterator = mock(RowIterator.class);
    when(rowIterator.hasNext()).thenAnswer(invocation -> iterator.hasNext());
    when(rowIterator.next()).thenAnswer(invocation -> iterator.next());
    return rowIterator;
  }

  private static Row jsonRow(JsonObject json) {
    var row = mock(Row.class);
    when(row.getJsonObject("jsonb")).thenReturn(json);
    return row;
  }

  @Test
  public void testGetMigrationName() {
    assertEquals("itemDataMigration", migrationService.getMigrationName());
  }

  @Test
  public void testRetryOnDeadlockThenSuccess() {
    var calls = new AtomicInteger();
    when(postgresClient.withTrans(any())).thenAnswer(invocation ->
      calls.incrementAndGet() == 1
        ? Future.failedFuture(new PgException("deadlock", "ERROR", "40P01", "deadlock detected"))
        : Future.succeededFuture());

    var result = migrationService.runMigrationForIds(Set.of("holdingsId1")).toCompletionStage()
      .toCompletableFuture().join();

    assertEquals(1, result.processed());
    assertEquals(0, result.failed());
    assertEquals(2, calls.get());
  }

  @Test
  public void testRetriesExhausted() {
    var calls = new AtomicInteger();
    when(postgresClient.withTrans(any())).thenAnswer(invocation -> {
      calls.incrementAndGet();
      return Future.failedFuture(new PgException("serialization", "ERROR", "40001", "could not serialize"));
    });

    var result = migrationService.runMigrationForIds(Set.of("holdingsId1")).toCompletionStage()
      .toCompletableFuture().join();

    assertEquals(0, result.processed());
    assertEquals(Set.of("holdingsId1"), result.failures().keySet());
    assertEquals(3, calls.get());
  }

  @Test
  public void testNoRetryOnOtherError() {
    var calls = new AtomicInteger();
    when(postgresClient.withTrans(any())).thenAnswer(invocation -> {
      calls.incrementAndGet();
      return Future.failedFuture(new PgException("fk", "ERROR", "23503", "fk violation"));
    });

    var future = migrationService.runMigrationForIds(Set.of("holdingsId1"));

    assertTrue(future.succeeded());
    assertEquals(1, future.result().failed());
    assertEquals(1, calls.get());
  }

  @Test
  public void testParentInstanceIsCleanedAfterInstanceTriggerError() {
    var calls = new AtomicInteger();
    when(postgresClient.getSchemaName()).thenReturn("tenant_mod");
    when(postgresClient.withTrans(any())).thenAnswer(invocation -> calls.incrementAndGet() == 1
      ? Future.failedFuture(instanceTriggerError())
      : Future.succeededFuture());
    var cleanupRows = emptyRows();
    when(postgresClient.execute(anyString(), any(Tuple.class))).thenReturn(Future.succeededFuture(cleanupRows));

    var result = migrationService.runMigrationForIds(Set.of(UUID.randomUUID().toString())).toCompletionStage()
      .toCompletableFuture().join();

    assertEquals(1, result.processed());
    assertEquals(2, calls.get());
    verify(postgresClient).execute(anyString(), any(Tuple.class));
  }

  @Test
  public void testParentInstanceIsCleanedOnlyOnce() {
    when(postgresClient.getSchemaName()).thenReturn("tenant_mod");
    when(postgresClient.withTrans(any())).thenAnswer(invocation -> Future.failedFuture(instanceTriggerError()));
    var cleanupRows = emptyRows();
    when(postgresClient.execute(anyString(), any(Tuple.class))).thenReturn(Future.succeededFuture(cleanupRows));

    var result = migrationService.runMigrationForIds(Set.of(UUID.randomUUID().toString())).toCompletionStage()
      .toCompletableFuture().join();

    assertEquals(1, result.failed());
    verify(postgresClient, times(2)).withTrans(any());
  }

  private static PgException instanceTriggerError() {
    // message, severity, code, detail, hint, position, internal position, internal query, where, file, line,
    // routine, schema, table, column, data type, constraint
    return new PgException("fk", "ERROR", "23503", "fk violation", null, null, null, null,
      "PL/pgSQL function update_instance_statistical_code() line 13 at SQL statement", null, null, null, null,
      "instance_statistical_code", null, null, "fk_statistical_code_id");
  }

  @SuppressWarnings("unchecked")
  private static RowSet<Row> emptyRows() {
    var rowSet = mock(RowSet.class);
    when(rowSet.iterator()).thenAnswer(invocation -> rowIterator(List.of()));
    return rowSet;
  }

  @Test
  public void testFailedHoldingsDoesNotStopOthers() {
    when(postgresClient.withTrans(any()))
      .thenReturn(Future.failedFuture(new PgException("fk", "ERROR", "23503", "fk violation")))
      .thenReturn(Future.succeededFuture())
      .thenReturn(Future.succeededFuture());

    var result = migrationService.runMigrationForIds(Set.of("h1", "h2", "h3")).toCompletionStage()
      .toCompletableFuture().join();

    assertEquals(2, result.processed());
    assertEquals(1, result.failed());
    verify(postgresClient, times(3)).withTrans(any());
  }

  @Test
  public void testStatisticalCodeIds() {
    var valid = Set.of("11111111-1111-1111-1111-111111111111", "11111111-aaaa-1111-1111-111111111111",
      "22222222-2222-2222-2222-222222222222");
    var item = new JsonObject().put("statisticalCodeIds", new JsonArray()
      .add("11111111-1111-1111-1111-111111111111")
      .add("33333333-3333-3333-3333-333333333333")
      .add("11111111-aaaa-1111-1111-111111111111")
      .add("11111111-AAAA-1111-1111-111111111111")
      .add(5).add((String) null).add("")
      .add("22222222-2222-2222-2222-222222222222"));

    assertTrue(ItemDataMigrationService.fixStatisticalCodeIds(item, valid));
    assertEquals(new JsonArray().add("11111111-1111-1111-1111-111111111111")
      .add("11111111-aaaa-1111-1111-111111111111")
      .add("22222222-2222-2222-2222-222222222222"), item.getJsonArray("statisticalCodeIds"));
  }

  @Test
  public void testStatisticalCodeIdsAllInvalidKeepsEmptyArray() {
    var item = new JsonObject().put("statisticalCodeIds", new JsonArray().add("bad"));

    assertTrue(ItemDataMigrationService.fixStatisticalCodeIds(item, Set.of()));
    assertTrue(item.containsKey("statisticalCodeIds"));
    assertEquals(new JsonArray(), item.getJsonArray("statisticalCodeIds"));
  }

  @Test
  public void testStatisticalCodeIdsUpperCaseKept() {
    var upper = "11111111-AAAA-1111-1111-111111111111";
    var item = new JsonObject().put("statisticalCodeIds", new JsonArray().add(upper));

    assertFalse(ItemDataMigrationService.fixStatisticalCodeIds(item, Set.of(upper.toLowerCase())));
    assertEquals(new JsonArray().add(upper), item.getJsonArray("statisticalCodeIds"));
  }

  @Test
  public void testStatisticalCodeIdsNullMissingAndNonArray() {
    var nullItem = new JsonObject().putNull("statisticalCodeIds");
    assertTrue(ItemDataMigrationService.fixStatisticalCodeIds(nullItem, Set.of()));
    assertEquals(new JsonArray(), nullItem.getJsonArray("statisticalCodeIds"));

    var missing = new JsonObject();
    assertFalse(ItemDataMigrationService.fixStatisticalCodeIds(missing, Set.of()));
    assertFalse(missing.containsKey("statisticalCodeIds"));

    var scalar = new JsonObject().put("statisticalCodeIds", "abc");
    assertTrue(ItemDataMigrationService.fixStatisticalCodeIds(scalar, Set.of()));
    assertEquals(new JsonArray(), scalar.getJsonArray("statisticalCodeIds"));
  }

  @Test
  public void testCallNumberTypeIds() {
    var valid = Set.of("aaaaaaaa-1111-1111-1111-111111111111");
    var item = new JsonObject()
      .put("itemLevelCallNumberTypeId", "AAAAAAAA-1111-1111-1111-111111111111")
      .put("effectiveCallNumberComponents", new JsonObject()
        .put("typeId", "")
        .put("callNumber", "abc"));

    assertTrue(ItemDataMigrationService.fixCallNumberTypeIds(item, valid));
    // a valid id in upper case is kept, the foreign key compares uuid values
    assertEquals("AAAAAAAA-1111-1111-1111-111111111111", item.getString("itemLevelCallNumberTypeId"));
    assertFalse(item.getJsonObject("effectiveCallNumberComponents").containsKey("typeId"));
    assertEquals("abc", item.getJsonObject("effectiveCallNumberComponents").getString("callNumber"));
  }

  @Test
  public void testCallNumberTypeIdsValidAndNullKept() {
    var id = "11111111-1111-1111-1111-111111111111";
    var item = new JsonObject()
      .put("itemLevelCallNumberTypeId", id)
      .put("effectiveCallNumberComponents", new JsonObject().putNull("typeId"));

    assertFalse(ItemDataMigrationService.fixCallNumberTypeIds(item, Set.of(id)));
    assertEquals(id, item.getString("itemLevelCallNumberTypeId"));
    assertTrue(item.getJsonObject("effectiveCallNumberComponents").containsKey("typeId"));
  }

  @Test
  public void testEmptyEffectiveCallNumberComponentsRemoved() {
    var item = new JsonObject().put("effectiveCallNumberComponents", new JsonObject().put("typeId", "garbage"));

    assertTrue(ItemDataMigrationService.fixCallNumberTypeIds(item, Set.of()));
    assertFalse(item.containsKey("effectiveCallNumberComponents"));
  }
}
