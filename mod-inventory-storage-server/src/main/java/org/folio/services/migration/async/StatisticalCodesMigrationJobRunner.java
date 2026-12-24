package org.folio.services.migration.async;

import static java.lang.String.format;
import static org.folio.services.migration.async.StatisticalCodesMigrationConfig.JSONB_FIELD;

import java.util.List;
import org.folio.rest.jaxrs.model.AffectedEntity;

/**
 * Publishes the ids of the source records with a non-empty statisticalCodeIds value (JSON null and a missing value
 * are not published). The condition matches the expression index on statisticalCodeIds of the instance table
 * ({@code left(lower(jsonb->>'statisticalCodeIds'), 600)}), so only the instances with a non-empty array are read.
 * The holdings_record table has no such index: the count and the select of holdings records are full table scans.
 */
public class StatisticalCodesMigrationJobRunner extends AbstractAsyncMigrationJobRunner {

  private static final String WHERE_SQL = " FROM %1$s.%2$s"
    + " WHERE left(lower(jsonb->>'%3$s'), 600) < '[]' OR left(lower(jsonb->>'%3$s'), 600) > '[]'";

  private final StatisticalCodesMigrationConfig config;

  public StatisticalCodesMigrationJobRunner(StatisticalCodesMigrationConfig config) {
    this.config = config;
  }

  @Override
  public String getMigrationName() {
    return config.migrationName();
  }

  @Override
  public List<AffectedEntity> getAffectedEntities() {
    return List.of(config.affectedEntity());
  }

  @Override
  protected String selectSql(String schemaName) {
    return "SELECT id" + format(WHERE_SQL, schemaName, config.sourceTable(), JSONB_FIELD);
  }

  @Override
  protected String countSql(String schemaName) {
    return "SELECT count(*)" + format(WHERE_SQL, schemaName, config.sourceTable(), JSONB_FIELD);
  }
}
