package org.folio.services.migration.async;

import java.util.Map;

/**
 * Result of processing a batch of record ids by a migration service.
 *
 * @param processed number of records processed successfully
 * @param failures failed record ids with the cause of the failure
 */
public record MigrationBatchResult(int processed, Map<String, Throwable> failures) {

  public MigrationBatchResult {
    failures = Map.copyOf(failures);
  }

  public int failed() {
    return failures.size();
  }
}
