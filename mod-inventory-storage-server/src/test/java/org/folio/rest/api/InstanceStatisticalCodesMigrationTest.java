package org.folio.rest.api;

import static org.folio.services.migration.async.StatisticalCodesMigrationConfig.INSTANCE_STATISTICAL_CODES_CONFIG;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

import java.util.UUID;
import org.folio.services.migration.async.StatisticalCodesMigrationConfig;
import org.junit.Test;

public class InstanceStatisticalCodesMigrationTest extends StatisticalCodesMigrationTestBase {

  @Override
  protected StatisticalCodesMigrationConfig config() {
    return INSTANCE_STATISTICAL_CODES_CONFIG;
  }

  @Override
  protected String recordId(int n) {
    return String.format("00000000-0000-4000-8000-%012d", n);
  }

  @Override
  protected void insertRecord(int n, String codesJson) {
    var id = recordId(n);
    sql("INSERT INTO %s.instance (id, jsonb) VALUES ('" + id + "', "
      + "'{\"id\":\"" + id + "\",\"title\":\"t" + n + "\",\"statisticalCodeIds\":" + codesJson + "}'::jsonb)");
  }

  @Test
  public void holdingsTriggerOnInstanceWithNullCodesDoesNotFail() {
    insertRecord(1, "null");
    // the holdings trigger updates complete_updated_date of the instance and fires the instance trigger
    var holdingsId = UUID.randomUUID();
    sql("INSERT INTO %s.holdings_record (id, jsonb, instanceid) VALUES ('" + holdingsId + "', "
      + "'{\"id\":\"" + holdingsId + "\",\"instanceId\":\"" + recordId(1) + "\"}'::jsonb, '"
      + recordId(1) + "')");
    sql("DELETE FROM %s.holdings_record WHERE id = '" + holdingsId + "'");
    assertThat(joinCount(), is(0L));
  }
}
