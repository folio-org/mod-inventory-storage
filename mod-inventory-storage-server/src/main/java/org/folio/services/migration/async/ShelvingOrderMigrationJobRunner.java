package org.folio.services.migration.async;

import static java.lang.String.format;
import static org.folio.services.migration.MigrationName.ITEM_SHELVING_ORDER_MIGRATION;

import java.util.Collections;
import java.util.List;
import org.folio.rest.jaxrs.model.AffectedEntity;

public class ShelvingOrderMigrationJobRunner extends AbstractAsyncMigrationJobRunner {

  private static final String SELECT_SQL = "SELECT id FROM %s "
                                           + "WHERE jsonb->>'effectiveCallNumberComponents' IS NOT NULL";
  private static final String COUNT_SQL = "SELECT count(*) FROM %s "
                                          + "WHERE jsonb->>'effectiveCallNumberComponents' IS NOT NULL";

  @Override
  public String getMigrationName() {
    return ITEM_SHELVING_ORDER_MIGRATION.getValue();
  }

  @Override
  public List<AffectedEntity> getAffectedEntities() {
    return Collections.singletonList(AffectedEntity.ITEM);
  }

  @Override
  protected String selectSql(String schemaName) {
    return format(SELECT_SQL, schemaName + ".item");
  }

  @Override
  protected String countSql(String schemaName) {
    return format(COUNT_SQL, schemaName + ".item");
  }
}
