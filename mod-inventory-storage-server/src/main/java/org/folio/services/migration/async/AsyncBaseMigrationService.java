package org.folio.services.migration.async;

import io.vertx.core.Future;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.folio.rest.persist.PostgresClient;
import org.folio.services.migration.BaseMigrationService;

public abstract class AsyncBaseMigrationService extends BaseMigrationService {
  private Set<String> idsForMigration = new HashSet<>();

  protected AsyncBaseMigrationService(String fromVersion, PostgresClient client) {
    super(fromVersion, client);
  }

  /**
   * Processes the records with the given ids. By default, all ids are processed in one run;
   * if the run fails, all ids are reported as failed with the same cause.
   */
  public Future<MigrationBatchResult> runMigrationForIds(Set<String> ids) {
    this.idsForMigration = ids;
    return runMigration()
      .map(notUsed -> new MigrationBatchResult(ids.size(), Map.of()))
      .otherwise(error -> new MigrationBatchResult(0, failAll(ids, error)));
  }

  protected Set<String> getIdsForMigration() {
    return idsForMigration;
  }

  private static Map<String, Throwable> failAll(Set<String> ids, Throwable error) {
    var failures = new HashMap<String, Throwable>();
    ids.forEach(id -> failures.put(id, error));
    return failures;
  }
}
