package org.folio.rest.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class InstanceCustomLinkApiTest {

  @ParameterizedTest
  @CsvSource(nullValues = "NULL", value = {
    "NULL, cql.allRecords=1 sortBy name",
    "'', cql.allRecords=1 sortBy name",
    "'  ', cql.allRecords=1 sortBy name",
    "source==LOCAL, source==LOCAL sortBy name",
    "name==sortBy, name==sortBy sortBy name",
    "cql.allRecords=1 sortBy linkText, cql.allRecords=1 sortBy linkText",
    "source==LOCAL sortBy name/sort.descending, source==LOCAL sortBy name/sort.descending",
    "name==(, name==("
  })
  void withDefaultSort(String query, String expected) {
    assertEquals(expected, InstanceCustomLinkApi.withDefaultSort(query));
  }
}
