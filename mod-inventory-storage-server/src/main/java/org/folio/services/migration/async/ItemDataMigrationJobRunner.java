package org.folio.services.migration.async;

import static java.lang.String.format;
import static org.folio.rest.impl.ItemStorageApi.ITEM_TABLE;
import static org.folio.services.migration.MigrationName.ITEM_DATA_MIGRATION;

import java.util.Collections;
import java.util.List;
import org.folio.rest.jaxrs.model.AffectedEntity;

public class ItemDataMigrationJobRunner extends AbstractAsyncMigrationJobRunner {

  private static final String SELECT_SQL =
    "SELECT DISTINCT holdingsrecordid AS id FROM %s WHERE holdingsrecordid IS NOT NULL";
  private static final String COUNT_SQL = "SELECT count(DISTINCT holdingsrecordid) FROM %s";

  @Override
  public String getMigrationName() {
    return ITEM_DATA_MIGRATION.getValue();
  }

  @Override
  public List<AffectedEntity> getAffectedEntities() {
    return Collections.singletonList(AffectedEntity.ITEM);
  }

  @Override
  protected String selectSql(String schemaName) {
    return format(SELECT_SQL, schemaName + "." + ITEM_TABLE);
  }

  @Override
  protected String countSql(String schemaName) {
    return format(COUNT_SQL, schemaName + "." + ITEM_TABLE);
  }
}
