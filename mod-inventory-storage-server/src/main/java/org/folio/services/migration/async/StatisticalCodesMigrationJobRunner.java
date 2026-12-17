package org.folio.services.migration.async;

import static java.lang.String.format;
import static org.folio.services.migration.async.StatisticalCodesMigrationConfig.JSONB_FIELD;

import java.util.List;
import org.folio.rest.jaxrs.model.AffectedEntity;

/**
 * Publishes the ids of the source records with a non-empty statisticalCodeIds value.
 */
public class StatisticalCodesMigrationJobRunner extends AbstractAsyncMigrationJobRunner {

  private static final String WHERE_SQL = " FROM %1$s.%2$s"
    + " WHERE jsonb->'%3$s' IS NOT NULL AND jsonb->'%3$s' <> '[]'::jsonb";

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
