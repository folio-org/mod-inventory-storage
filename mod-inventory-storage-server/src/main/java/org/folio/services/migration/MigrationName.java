package org.folio.services.migration;

public enum MigrationName {

  ITEM_ORDER_MIGRATION("itemOrderMigration"),
  ITEM_SHELVING_ORDER_MIGRATION("itemShelvingOrderMigration"),
  INSTANCE_STATISTICAL_CODES("instanceStatisticalCodes"),
  HOLDINGS_STATISTICAL_CODES("holdingsStatisticalCodes");

  private final String value;

  MigrationName(String value) {
    this.value = value;
  }

  public String getValue() {
    return value;
  }

  @Override
  public String toString() {
    return String.valueOf(value);
  }
}
