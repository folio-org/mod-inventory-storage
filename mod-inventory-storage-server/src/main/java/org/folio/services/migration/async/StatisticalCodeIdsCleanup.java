package org.folio.services.migration.async;

import static org.apache.logging.log4j.LogManager.getLogger;

import io.vertx.core.Future;
import io.vertx.pgclient.PgException;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.Tuple;
import java.util.UUID;
import java.util.function.Supplier;
import org.apache.logging.log4j.Logger;
import org.folio.rest.persist.PostgresClient;
import org.folio.services.migration.async.ReferenceIdsCache.ReferenceIds;

/**
 * SQL that removes invalid values from jsonb->'statisticalCodeIds' of one record: values that are not strings,
 * strings that are not ids of existing statistical codes (compared case-insensitively) and, when the record is
 * rewritten, duplicates. The first occurrence, the original order and the original case are kept.
 * A record is rewritten only if its array changes; JSON null and a missing value are not touched.
 *
 * <p>The valid ids are passed as the JSON array parameter $2 (lower case, from {@link ReferenceIdsCache}).
 * The fast path {@code codes <@ $2} accepts almost every record without unnesting the array. The migrations run in
 * a maintenance window, so statistical codes do not change while they run and $2 is the complete list.
 *
 * <p>Every statement returns one row (if the record exists) with old_codes, new_codes and updated.
 */
public final class StatisticalCodeIdsCleanup {

  static final String INSTANCE_TABLE = "instance";
  static final String HOLDINGS_TABLE = "holdings_record";
  private static final String INSTANCE_TRIGGER_FUNCTION = "update_instance_statistical_code";
  private static final String INSTANCE_JOIN_TABLE = "instance_statistical_code";
  private static final String FOREIGN_KEY_VIOLATION = "23503";
  private static final String INVALID_TEXT_REPRESENTATION = "22P02";
  private static final Logger log = getLogger(StatisticalCodeIdsCleanup.class);

  // %1$s schema, %2$s table, %3$s condition that selects the record
  private static final String CLEAN_CTE = "src AS ("
    + " SELECT id, jsonb->'statisticalCodeIds' AS codes FROM %1$s.%2$s WHERE %3$s FOR NO KEY UPDATE),"
    + " clean AS ("
    + " SELECT src.id, src.codes,"
    // a $2 that is not an array (a programming error) must not remove any code
    + " CASE WHEN jsonb_typeof(src.codes) IS DISTINCT FROM 'array' OR jsonb_typeof($2::jsonb) <> 'array'"
    + " OR src.codes <@ $2::jsonb THEN src.codes"
    + " ELSE (SELECT COALESCE(jsonb_agg(v.code ORDER BY v.ord), '[]'::jsonb) FROM ("
    + " SELECT DISTINCT ON (lower(e.code #>> '{}')) e.code, e.ord"
    + " FROM jsonb_array_elements(src.codes) WITH ORDINALITY AS e(code, ord)"
    + " WHERE jsonb_typeof(e.code) = 'string' AND $2::jsonb ? lower(e.code #>> '{}')"
    + " ORDER BY lower(e.code #>> '{}'), e.ord) AS v)"
    + " END AS new_codes"
    + " FROM src),"
    + " upd AS ("
    + " UPDATE %1$s.%2$s AS t SET jsonb = jsonb_set(t.jsonb, '{statisticalCodeIds}', clean.new_codes)"
    + " FROM clean WHERE t.id = clean.id AND clean.new_codes IS DISTINCT FROM clean.codes"
    + " RETURNING t.id)";

  private static final String RESULT = " SELECT clean.id, clean.codes::text AS old_codes,"
    + " clean.new_codes::text AS new_codes, EXISTS (SELECT 1 FROM upd) AS updated FROM clean";

  // %4$s join table, %5$s join table column with the record id
  private static final String POPULATE_CTE = ", ins AS ("
    + " INSERT INTO %1$s.%4$s (%5$s, statistical_code_id)"
    + " SELECT DISTINCT clean.id, lower(code)::uuid FROM clean"
    + " CROSS JOIN LATERAL jsonb_array_elements_text("
    + " CASE WHEN jsonb_typeof(clean.new_codes) = 'array' THEN clean.new_codes ELSE '[]'::jsonb END) AS code"
    + " WHERE $2::jsonb ? lower(code)"
    + " ON CONFLICT DO NOTHING"
    + " RETURNING 1)";

  private static final String PARENT_INSTANCE_CONDITION =
    "id = (SELECT instanceid FROM %1$s." + HOLDINGS_TABLE + " WHERE id = $1)";

  private StatisticalCodeIdsCleanup() {
  }

  /**
   * Cleans the record with id $1 and populates its join table rows from the cleaned array.
   * The row is locked, so a concurrent update of the record cannot leave stale join rows.
   */
  static String cleanAndPopulateSql(String schemaName, StatisticalCodesMigrationConfig config) {
    return "WITH " + CLEAN_CTE.formatted(schemaName, config.sourceTable(), "id = $1")
      + POPULATE_CTE.formatted(schemaName, config.sourceTable(), null, config.joinTable(), config.joinSourceColumn())
      + RESULT;
  }

  /**
   * Cleans the instance of the holdings record with id $1.
   */
  static String cleanParentInstanceSql(String schemaName) {
    return "WITH " + CLEAN_CTE.formatted(schemaName, INSTANCE_TABLE, PARENT_INSTANCE_CONDITION.formatted(schemaName))
      + RESULT;
  }

  /**
   * Parameters $1 (record id) and $2 (valid ids). $2 must be a JsonArray: a String would be sent as a JSON string.
   */
  static Tuple params(String id, ReferenceIds statisticalCodes) {
    return Tuple.of(UUID.fromString(id), statisticalCodes.json());
  }

  /**
   * Logs the change if the statement rewrote the record.
   */
  static void logChange(String migrationName, String table, RowSet<Row> rows) {
    for (Row row : rows) {
      if (Boolean.TRUE.equals(row.getBoolean("updated"))) {
        log.info("logChange:: Removed invalid statisticalCodeIds [migration={}, table={}, id={}, old={}, new={}]",
          migrationName, table, row.getUUID("id"), row.getString("old_codes"), row.getString("new_codes"));
      }
    }
  }

  /**
   * Runs the action; if it fails because the statistical code trigger of the parent instance cannot handle the
   * instance's statisticalCodeIds, cleans the instance of the holdings record and runs the action once more.
   */
  static <T> Future<T> withParentInstanceCleanup(PostgresClient postgresClient, String migrationName,
                                                 String holdingsId, ReferenceIds statisticalCodes,
                                                 Supplier<Future<T>> action) {
    return action.get().recover(error -> {
      if (!isInstanceStatisticalCodeError(error)) {
        return Future.failedFuture(error);
      }
      log.info("withParentInstanceCleanup:: Cleaning the instance of holdings record {} after: {}",
        holdingsId, error.getMessage());
      return postgresClient.execute(cleanParentInstanceSql(postgresClient.getSchemaName()),
          params(holdingsId, statisticalCodes))
        .onSuccess(rows -> logChange(migrationName, INSTANCE_TABLE, rows))
        .compose(notUsed -> action.get());
    });
  }

  static boolean isInstanceStatisticalCodeError(Throwable error) {
    for (Throwable t = error; t != null; t = t.getCause()) {
      if (t instanceof PgException pgException) {
        var state = pgException.getSqlState();
        if (!FOREIGN_KEY_VIOLATION.equals(state) && !INVALID_TEXT_REPRESENTATION.equals(state)) {
          return false;
        }
        var where = pgException.getWhere();
        return INSTANCE_JOIN_TABLE.equals(pgException.getTable())
               || where != null && where.contains(INSTANCE_TRIGGER_FUNCTION);
      }
    }
    return false;
  }
}
