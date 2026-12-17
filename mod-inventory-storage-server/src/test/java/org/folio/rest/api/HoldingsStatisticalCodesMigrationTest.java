package org.folio.rest.api;

import static org.folio.services.migration.async.StatisticalCodesMigrationConfig.HOLDINGS_STATISTICAL_CODES_CONFIG;

import org.folio.services.migration.async.StatisticalCodesMigrationConfig;

public class HoldingsStatisticalCodesMigrationTest extends StatisticalCodesMigrationTestBase {

  private static final String PARENT_INSTANCE_ID = "00000000-0000-4000-8000-0000000000aa";

  @Override
  protected StatisticalCodesMigrationConfig config() {
    return HOLDINGS_STATISTICAL_CODES_CONFIG;
  }

  @Override
  protected String recordId(int n) {
    return String.format("00000000-0000-4000-9000-%012d", n);
  }

  @Override
  protected void insertRecord(int n, String codesJson) {
    var id = recordId(n);
    sql("INSERT INTO %s.holdings_record (id, jsonb, instanceid) VALUES ('" + id + "', "
      + "'{\"id\":\"" + id + "\",\"instanceId\":\"" + PARENT_INSTANCE_ID + "\",\"statisticalCodeIds\":"
      + codesJson + "}'::jsonb, '" + PARENT_INSTANCE_ID + "')");
  }

  @Override
  protected void setUpParents() {
    sql("INSERT INTO %s.instance (id, jsonb) VALUES ('" + PARENT_INSTANCE_ID + "', "
      + "'{\"id\":\"" + PARENT_INSTANCE_ID + "\",\"title\":\"parent\"}'::jsonb)");
  }

  @Override
  protected void cleanUpParents() {
    sql("DELETE FROM %s.instance_statistical_code WHERE instance_id = '" + PARENT_INSTANCE_ID + "'");
    sql("DELETE FROM %s.instance WHERE id = '" + PARENT_INSTANCE_ID + "'");
  }
}
