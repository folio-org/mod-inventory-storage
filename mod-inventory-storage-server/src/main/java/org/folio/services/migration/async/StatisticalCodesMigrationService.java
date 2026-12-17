package org.folio.services.migration.async;

import static java.lang.String.format;
import static org.folio.services.migration.async.StatisticalCodesMigrationConfig.JOIN_REFERENCE_COLUMN;
import static org.folio.services.migration.async.StatisticalCodesMigrationConfig.JSONB_FIELD;
import static org.folio.services.migration.async.StatisticalCodesMigrationConfig.REFERENCE_TABLE;

import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowStream;
import io.vertx.sqlclient.Tuple;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.folio.rest.persist.Conn;
import org.folio.rest.persist.PgUtil;
import org.folio.rest.persist.PostgresClient;

/**
 * Populates a statistical code join table for one source record per transaction.
 * The source record is locked with FOR SHARE and never updated; invalid, duplicate and existing codes are skipped.
 */
public class StatisticalCodesMigrationService extends AsyncBaseMigrationService {

  private static final String FROM_VERSION = "29.1.0";

  // The source row is locked with FOR SHARE, so a concurrent update of statisticalCodeIds (whose trigger deletes
  // and re-inserts the join rows) waits for this statement and the statement never inserts rows from an old value.
  private static final String INSERT_SQL = "WITH src AS ("
    + " SELECT id, jsonb FROM %1$s.%2$s WHERE id = $1 FOR SHARE),"
    + " codes AS ("
    + " SELECT src.id AS owner_id, lower(code) AS code FROM src"
    + " CROSS JOIN LATERAL jsonb_array_elements_text("
    + " CASE WHEN jsonb_typeof(src.jsonb->'%3$s') = 'array' THEN src.jsonb->'%3$s' ELSE '[]'::jsonb END"
    + " ) AS code)"
    + " INSERT INTO %1$s.%4$s (%5$s, %6$s)"
    + " SELECT DISTINCT codes.owner_id, ref.id FROM codes JOIN %1$s.%7$s ref ON ref.id::text = codes.code"
    + " ON CONFLICT DO NOTHING";

  private final StatisticalCodesMigrationConfig config;
  private final PostgresClient postgresClient;
  private final Vertx vertx;
  private final int concurrency;

  public StatisticalCodesMigrationService(StatisticalCodesMigrationConfig config, PostgresClient postgresClient,
                                          Vertx vertx, int concurrency) {
    super(FROM_VERSION, postgresClient);
    this.config = config;
    this.postgresClient = postgresClient;
    this.vertx = vertx;
    this.concurrency = concurrency;
  }

  public StatisticalCodesMigrationService(StatisticalCodesMigrationConfig config, Context context,
                                          Map<String, String> headers, int concurrency) {
    this(config, PgUtil.postgresClient(context, headers), context.owner(), concurrency);
  }

  @Override
  public Future<MigrationBatchResult> runMigrationForIds(Set<String> ids) {
    return MigrationProcessing.processEach(ids, concurrency, this::processRecord);
  }

  @Override
  public String getMigrationName() {
    return config.migrationName();
  }

  @Override
  protected Future<RowStream<Row>> openStream(Conn connection) {
    throw new UnsupportedOperationException("This method is not supported in StatisticalCodesMigrationService");
  }

  @Override
  protected Future<Integer> updateBatch(List<Row> batch, Conn connection) {
    throw new UnsupportedOperationException("This method is not supported in StatisticalCodesMigrationService");
  }

  String insertSql() {
    return format(INSERT_SQL, postgresClient.getSchemaName(), config.sourceTable(), JSONB_FIELD,
      config.joinTable(), config.joinSourceColumn(), JOIN_REFERENCE_COLUMN, REFERENCE_TABLE);
  }

  private Future<Void> processRecord(String id) {
    return MigrationProcessing.withRetry(vertx, getMigrationName() + " record " + id,
      () -> postgresClient.execute(insertSql(), Tuple.of(UUID.fromString(id))).mapEmpty());
  }
}
