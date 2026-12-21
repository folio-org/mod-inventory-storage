package org.folio.services.migration.async;

import static org.apache.logging.log4j.LogManager.getLogger;
import static org.folio.rest.impl.ItemStorageApi.ITEM_TABLE;
import static org.folio.services.migration.MigrationName.ITEM_DATA_MIGRATION;
import static org.folio.services.migration.async.ReferenceIdsCache.CALL_NUMBER_TYPE_TABLE;
import static org.folio.services.migration.async.ReferenceIdsCache.STATISTICAL_CODE_TABLE;

import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.RowStream;
import io.vertx.sqlclient.Tuple;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.apache.logging.log4j.Logger;
import org.folio.persist.ItemRepository;
import org.folio.rest.persist.Conn;
import org.folio.rest.persist.PgUtil;
import org.folio.rest.persist.PostgresClient;
import org.folio.services.migration.async.ReferenceIdsCache.ReferenceIds;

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

  protected final PostgresClient postgresClient;
  protected final ItemRepository itemRepository;
  private final Vertx vertx;
  private final int concurrency;
  private final Function<String, Future<ReferenceIds>> referenceIds;

  public ItemDataMigrationService(PostgresClient postgresClient, ItemRepository itemRepository, Vertx vertx,
                                  int concurrency) {
    this(postgresClient, itemRepository, vertx, concurrency, table -> ReferenceIdsCache.get(postgresClient, table));
  }

  /**
   * Creates the service.
   *
   * @param referenceIds returns the ids of a reference table (statistical_code, call_number_type)
   */
  public ItemDataMigrationService(PostgresClient postgresClient, ItemRepository itemRepository, Vertx vertx,
                                  int concurrency, Function<String, Future<ReferenceIds>> referenceIds) {
    super(FROM_VERSION, postgresClient);
    this.postgresClient = postgresClient;
    this.itemRepository = itemRepository;
    this.vertx = vertx;
    this.concurrency = concurrency;
    this.referenceIds = referenceIds;
  }

  public ItemDataMigrationService(Context context, Map<String, String> headers, int concurrency) {
    this(PgUtil.postgresClient(context, headers), new ItemRepository(context, headers), context.owner(),
      concurrency);
  }

  /**
   * Processes the items of every holdings record in its own transaction; a failed holdings record
   * is reported in the result and does not stop the others.
   */
  @Override
  public Future<MigrationBatchResult> runMigrationForIds(Set<String> ids) {
    return referenceIds.apply(STATISTICAL_CODE_TABLE)
      .compose(statisticalCodes -> referenceIds.apply(CALL_NUMBER_TYPE_TABLE)
        .compose(callNumberTypes -> MigrationProcessing.processEach(ids, concurrency,
          holdingsId -> processItemsForHoldings(holdingsId, statisticalCodes, callNumberTypes))));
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

  /**
   * An item update also updates the parent instance; if the instance trigger fails on the instance's
   * statisticalCodeIds, the instance is cleaned and the holdings record is processed once more.
   */
  private Future<Void> processItemsForHoldings(String holdingsId, ReferenceIds statisticalCodes,
                                               ReferenceIds callNumberTypes) {
    return StatisticalCodeIdsCleanup.withParentInstanceCleanup(postgresClient, getMigrationName(), holdingsId,
      statisticalCodes,
      () -> MigrationProcessing.withRetry(vertx, getMigrationName() + " items for holdings ID " + holdingsId,
        () -> runInTransaction(holdingsId, statisticalCodes.ids(), callNumberTypes.ids())));
  }

  private Future<Void> runInTransaction(String holdingsId, Set<String> statisticalCodeIds,
                                        Set<String> callNumberTypeIds) {
    var sql = ITEM_QUERY.formatted(itemRepository.getFullTableName());
    return postgresClient.withTrans(conn -> conn.execute(sql, Tuple.of(holdingsId))
        .map(rows -> mapAndUpdateItems(holdingsId, rows, statisticalCodeIds, callNumberTypeIds))
        .compose(items -> {
          log.debug("Migration: {} :: Updating items for holdings ID: {}", getMigrationName(), holdingsId);
          return conn.updateBatch(ITEM_TABLE, items);
        }))
      .mapEmpty();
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
    var itemCount = items.size();
    log.info("Migration: {} :: Holdings ID: {}, items processed: {}, changed by statistical codes: {}, "
        + "changed by call number: {}", getMigrationName(), holdingsId, itemCount, statisticalCodeChanges,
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
    if (value == null || value instanceof String str && validIds.contains(str.toLowerCase())) {
      return false;
    }
    log.debug("Item {}: field {}, removed value: {}", () -> owner.getString("id"), () -> field, () -> value);
    holder.remove(field);
    return true;
  }
}
