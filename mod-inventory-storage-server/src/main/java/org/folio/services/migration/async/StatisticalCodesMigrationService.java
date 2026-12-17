package org.folio.services.migration.async;

import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowStream;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.folio.rest.persist.Conn;
import org.folio.rest.persist.PgUtil;
import org.folio.rest.persist.PostgresClient;
import org.folio.services.migration.async.ReferenceIdsCache.ReferenceIds;

/**
 * Migrates one source record per transaction: removes invalid statisticalCodeIds from its jsonb
 * (see {@link StatisticalCodeIdsCleanup}) and populates the statistical code join table from the cleaned array.
 * For a holdings record whose rewrite fails on the trigger of its instance, the instance is cleaned first.
 */
public class StatisticalCodesMigrationService extends AsyncBaseMigrationService {

  private static final String FROM_VERSION = "29.1.0";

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

  @Override
  public Future<MigrationBatchResult> runMigrationForIds(Set<String> ids) {
    return ReferenceIdsCache.get(postgresClient, ReferenceIdsCache.STATISTICAL_CODE_TABLE)
      .compose(codes -> MigrationProcessing.processEach(ids, concurrency, id -> processRecord(id, codes)));
  }

  private Future<Void> processRecord(String id, ReferenceIds codes) {
    var sql = StatisticalCodeIdsCleanup.cleanAndPopulateSql(postgresClient.getSchemaName(), config);
    Supplier<Future<Void>> migrateRecord = () -> MigrationProcessing.withRetry(vertx,
      getMigrationName() + " record " + id,
      () -> postgresClient.execute(sql, StatisticalCodeIdsCleanup.params(id, codes))
        .onSuccess(rows -> StatisticalCodeIdsCleanup.logChange(getMigrationName(), config.sourceTable(), rows))
        .mapEmpty());
    if (!StatisticalCodeIdsCleanup.HOLDINGS_TABLE.equals(config.sourceTable())) {
      return migrateRecord.get();
    }
    return StatisticalCodeIdsCleanup.withParentInstanceCleanup(postgresClient, getMigrationName(), id, codes,
      migrateRecord);
  }
}
