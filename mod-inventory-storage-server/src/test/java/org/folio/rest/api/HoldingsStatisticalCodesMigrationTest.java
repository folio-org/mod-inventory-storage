package org.folio.rest.api;

import static org.folio.rest.jaxrs.model.AsyncMigrationJob.JobStatus.COMPLETED;
import static org.folio.services.migration.async.StatisticalCodesMigrationConfig.HOLDINGS_STATISTICAL_CODES_CONFIG;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;

import io.vertx.core.json.JsonArray;
import org.folio.services.migration.async.StatisticalCodesMigrationConfig;
import org.junit.Test;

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

  @Test
  public void invalidCodesOfParentInstanceAreRemovedToo() {
    insertRecord(1, "[\"" + CODE_1 + "\"]");
    // the holdings update also updates the parent instance, whose trigger fails on these values
    setCodesWithoutTriggers("instance", PARENT_INSTANCE_ID, "[\"not-a-uuid\", \"" + CODE_3 + "\", \"" + CODE_2 + "\"]");
    setCodesWithoutTriggers("holdings_record", recordId(1), "[\"" + CODE_1 + "\", \"" + CODE_3 + "\"]");
    sql("DELETE FROM %s." + config().joinTable());

    final var job = runMigration(COMPLETED);

    assertThat(codes(recordId(1)), is(new JsonArray().add(CODE_1)));
    assertThat(codes("instance", PARENT_INSTANCE_ID), is(new JsonArray().add(CODE_2)));
    assertThat(joinCount(), is(1L));
    assertThat(job.getFailed(), is(empty()));
  }
}
