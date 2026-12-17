package org.folio.services.migration.async;

import static org.folio.services.migration.MigrationName.HOLDINGS_STATISTICAL_CODES;
import static org.folio.services.migration.MigrationName.INSTANCE_STATISTICAL_CODES;

import org.folio.rest.jaxrs.model.AffectedEntity;

/**
 * Everything table-specific for a migration that populates a statistical code join table
 * from the statisticalCodeIds array of the source record.
 *
 * @param migrationName name of the migration
 * @param affectedEntity entity reported in async_migration_job
 * @param sourceTable table with the statisticalCodeIds array in jsonb
 * @param joinTable table to populate
 * @param joinSourceColumn join table column with the source record id
 */
public record StatisticalCodesMigrationConfig(String migrationName, AffectedEntity affectedEntity,
                                              String sourceTable, String joinTable, String joinSourceColumn) {

  public static final String JSONB_FIELD = "statisticalCodeIds";
  public static final String REFERENCE_TABLE = "statistical_code";
  public static final String JOIN_REFERENCE_COLUMN = "statistical_code_id";

  public static final StatisticalCodesMigrationConfig INSTANCE_STATISTICAL_CODES_CONFIG =
    new StatisticalCodesMigrationConfig(INSTANCE_STATISTICAL_CODES.getValue(), AffectedEntity.INSTANCE,
      "instance", "instance_statistical_code", "instance_id");

  public static final StatisticalCodesMigrationConfig HOLDINGS_STATISTICAL_CODES_CONFIG =
    new StatisticalCodesMigrationConfig(HOLDINGS_STATISTICAL_CODES.getValue(), AffectedEntity.HOLDINGS,
      "holdings_record", "holdings_record_statistical_code", "holdings_record_id");

  public static StatisticalCodesMigrationConfig[] all() {
    return new StatisticalCodesMigrationConfig[] {INSTANCE_STATISTICAL_CODES_CONFIG,
                                                  HOLDINGS_STATISTICAL_CODES_CONFIG};
  }
}
