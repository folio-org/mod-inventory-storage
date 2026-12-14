package org.folio.services.migration.async;

import static org.apache.logging.log4j.LogManager.getLogger;
import static org.folio.rest.impl.ItemStorageApi.ITEM_TABLE;
import static org.folio.services.migration.MigrationName.ITEM_DATA_MIGRATION;

import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.pgclient.PgException;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.RowStream;
import io.vertx.sqlclient.Tuple;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.logging.log4j.Logger;
import org.folio.persist.ItemRepository;
import org.folio.rest.persist.Conn;
import org.folio.rest.persist.PgUtil;
import org.folio.rest.persist.PostgresClient;

public class ItemDataMigrationService extends AsyncBaseMigrationService {

  private static final Logger log = getLogger(ItemDataMigrationService.class);

  private static final String FROM_VERSION = "29.1.0";

  private static final String ITEM_QUERY = """
    SELECT jsonb FROM %s
    WHERE holdingsrecordid = $1
    ORDER BY lower(jsonb ->> 'barcode'::text)
    FOR UPDATE;
    """;
  private static final String JSONB_COLUMN = "jsonb";

  private static final String ORDER_FIELD = "order";
  private static final String STATISTICAL_CODE_IDS_FIELD = "statisticalCodeIds";
  private static final String ITEM_CALL_NUMBER_TYPE_FIELD = "itemLevelCallNumberTypeId";
  private static final String EFFECTIVE_CALL_NUMBER_FIELD = "effectiveCallNumberComponents";
  private static final String TYPE_ID_FIELD = "typeId";
  private static final String ID_QUERY = "SELECT id FROM %s";
  private static final String STATISTICAL_CODE_TABLE = "statistical_code";
  private static final String CALL_NUMBER_TYPE_TABLE = "call_number_type";
  private static final String DEADLOCK_SQL_STATE = "40P01";
  private static final String SERIALIZATION_FAILURE_SQL_STATE = "40001";
  private static final int MAX_RETRIES = 2;
  private static final long RETRY_PAUSE_MS = 1000;

  protected final PostgresClient postgresClient;
  protected final ItemRepository itemRepository;
  private final Vertx vertx;

  public ItemDataMigrationService(PostgresClient postgresClient, ItemRepository itemRepository, Vertx vertx) {
    super(FROM_VERSION, postgresClient);
    this.postgresClient = postgresClient;
    this.itemRepository = itemRepository;
    this.vertx = vertx;
  }

  public ItemDataMigrationService(Context context, Map<String, String> headers) {
    this(PgUtil.postgresClient(context, headers), new ItemRepository(context, headers), context.owner());
  }

  @Override
  public Future<Void> runMigrationForIds(Set<String> ids) {
    var futures = ids.stream()
      .map(this::processItemsForHoldings)
      .toList();
    return Future.all(futures).mapEmpty();
  }

  @Override
  public String getMigrationName() {
    return ITEM_DATA_MIGRATION.getValue();
  }

  @Override
  protected Future<RowStream<Row>> openStream(Conn connection) {
    throw new UnsupportedOperationException("This method is not supported in ItemDataMigrationService");
  }

  @Override
  protected Future<Integer> updateBatch(List<Row> batch, Conn connection) {
    throw new UnsupportedOperationException("This method is not supported in ItemDataMigrationService");
  }

  private Future<Void> processItemsForHoldings(String holdingsId) {
    return processItemsForHoldings(holdingsId, 0);
  }

  private Future<Void> processItemsForHoldings(String holdingsId, int attempt) {
    return runInTransaction(holdingsId)
      .recover(error -> {
        if (attempt >= MAX_RETRIES || !isRetryable(error)) {
          return Future.failedFuture(error);
        }
        log.warn("Migration: {} :: Retrying items for holdings ID: {} after attempt {} due to: {}",
          getMigrationName(), holdingsId, attempt + 1, error.getMessage());
        Promise<Void> promise = Promise.promise();
        vertx.setTimer(RETRY_PAUSE_MS, timerId ->
          processItemsForHoldings(holdingsId, attempt + 1).onComplete(promise));
        return promise.future();
      });
  }

  private Future<Void> runInTransaction(String holdingsId) {
    var sql = ITEM_QUERY.formatted(itemRepository.getFullTableName());
    return postgresClient.withTrans(conn -> loadIds(conn, STATISTICAL_CODE_TABLE)
        .compose(statisticalCodeIds -> loadIds(conn, CALL_NUMBER_TYPE_TABLE)
          .compose(callNumberTypeIds -> conn.execute(sql, Tuple.of(holdingsId))
            .map(rows -> mapAndUpdateItems(holdingsId, rows, statisticalCodeIds, callNumberTypeIds))))
        .compose(items -> {
          log.debug("Migration: {} :: Updating items for holdings ID: {}", getMigrationName(), holdingsId);
          return conn.updateBatch(ITEM_TABLE, items);
        }))
      .mapEmpty();
  }

  private Future<Set<String>> loadIds(Conn conn, String table) {
    return conn.execute(ID_QUERY.formatted(itemRepository.getFullTableName(table)))
      .map(rows -> {
        Set<String> ids = new HashSet<>();
        for (Row row : rows) {
          ids.add(row.getUUID("id").toString());
        }
        return ids;
      });
  }

  private static boolean isRetryable(Throwable error) {
    for (Throwable t = error; t != null; t = t.getCause()) {
      if (t instanceof PgException pgException) {
        var state = pgException.getSqlState();
        return DEADLOCK_SQL_STATE.equals(state) || SERIALIZATION_FAILURE_SQL_STATE.equals(state);
      }
    }
    return false;
  }

  private JsonArray mapAndUpdateItems(String holdingsId, RowSet<Row> rows, Set<String> statisticalCodeIds,
                                      Set<String> callNumberTypeIds) {
    JsonArray items = new JsonArray();
    int order = 1;
    int statisticalCodeChanges = 0;
    int callNumberChanges = 0;
    for (Row row : rows) {
      var item = row.getJsonObject(JSONB_COLUMN);
      item.put(ORDER_FIELD, order++);
      if (fixStatisticalCodeIds(item, statisticalCodeIds)) {
        statisticalCodeChanges++;
      }
      if (fixCallNumberTypeIds(item, callNumberTypeIds)) {
        callNumberChanges++;
      }
      items.add(item);
    }
    log.info("Migration: {} :: Holdings ID: {}, items processed: {}, changed by statistical codes: {}, "
        + "changed by call number: {}", getMigrationName(), holdingsId, items.size(), statisticalCodeChanges,
      callNumberChanges);
    return items;
  }

  static boolean fixStatisticalCodeIds(JsonObject item, Set<String> validIds) {
    if (!item.containsKey(STATISTICAL_CODE_IDS_FIELD)) {
      return false;
    }
    var value = item.getValue(STATISTICAL_CODE_IDS_FIELD);
    // JSON null is replaced as well, trg_update_item_statistical_code fails on any value that is not an array
    if (!(value instanceof JsonArray codes)) {
      log.debug("Item {}: field {} replaced with [], removed value: {}", () -> item.getString("id"),
        () -> STATISTICAL_CODE_IDS_FIELD, () -> value);
      item.put(STATISTICAL_CODE_IDS_FIELD, new JsonArray());
      return true;
    }
    var removed = new JsonArray();
    var result = filterStatisticalCodes(codes, validIds, removed);
    if (removed.isEmpty()) {
      return false;
    }
    log.debug("Item {}: field {}, removed values: {}", () -> item.getString("id"),
      () -> STATISTICAL_CODE_IDS_FIELD, removed::encode);
    item.put(STATISTICAL_CODE_IDS_FIELD, result);
    return true;
  }

  private static JsonArray filterStatisticalCodes(JsonArray codes, Set<String> validIds, JsonArray removed) {
    var seen = new HashSet<String>();
    var result = new JsonArray();
    for (Object code : codes) {
      if (code instanceof String str && validIds.contains(str.toLowerCase()) && seen.add(str.toLowerCase())) {
        result.add(str);
      } else {
        removed.add(code);
      }
    }
    return result;
  }

  static boolean fixCallNumberTypeIds(JsonObject item, Set<String> validIds) {
    boolean changed = removeInvalidTypeId(item, ITEM_CALL_NUMBER_TYPE_FIELD, validIds, item);
    var components = item.getValue(EFFECTIVE_CALL_NUMBER_FIELD);
    if (components instanceof JsonObject componentsObject) {
      changed |= removeInvalidTypeId(componentsObject, TYPE_ID_FIELD, validIds, item);
      if (componentsObject.isEmpty()) {
        item.remove(EFFECTIVE_CALL_NUMBER_FIELD);
        changed = true;
      }
    }
    return changed;
  }

  private static boolean removeInvalidTypeId(JsonObject holder, String field,
                                             Set<String> validIds, JsonObject owner) {
    if (!holder.containsKey(field)) {
      return false;
    }
    var value = holder.getValue(field);
    if (value == null || value instanceof String str && validIds.contains(str)) {
      return false;
    }
    log.debug("Item {}: field {}, removed value: {}", () -> owner.getString("id"), () -> field, () -> value);
    holder.remove(field);
    return true;
  }
}
