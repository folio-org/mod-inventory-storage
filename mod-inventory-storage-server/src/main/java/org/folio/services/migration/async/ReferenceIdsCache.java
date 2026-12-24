package org.folio.services.migration.async;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.sqlclient.Row;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import org.folio.rest.persist.PostgresClient;

/**
 * Ids of a reference table (statistical_code, call_number_type) of a tenant, loaded once and shared by all
 * migration consumers of the JVM. The async migrations run in a maintenance window, so the reference data
 * does not change while they run; the entries expire to pick up changes for later manual runs.
 */
public final class ReferenceIdsCache {

  public static final String STATISTICAL_CODE_TABLE = "statistical_code";
  public static final String CALL_NUMBER_TYPE_TABLE = "call_number_type";
  private static final Duration EXPIRATION = Duration.ofMinutes(10);
  private static final Cache<String, Future<ReferenceIds>> CACHE = Caffeine.newBuilder()
    .expireAfterWrite(EXPIRATION)
    .maximumSize(1000)
    .build();

  private ReferenceIdsCache() {
  }

  /**
   * Returns the ids of the table in the schema of the PostgresClient. Concurrent calls share one query;
   * a failed load is not cached.
   */
  public static Future<ReferenceIds> get(PostgresClient postgresClient, String table) {
    var key = postgresClient.getSchemaName() + "." + table;
    var future = CACHE.get(key, k -> load(postgresClient, k));
    return future.onFailure(error -> CACHE.asMap().remove(key, future));
  }

  /**
   * Removes all entries; for tests that change the reference data.
   */
  public static void clear() {
    CACHE.invalidateAll();
  }

  private static Future<ReferenceIds> load(PostgresClient postgresClient, String fullTableName) {
    return postgresClient.execute("SELECT id FROM " + fullTableName)
      .map(rows -> {
        var ids = new HashSet<String>();
        for (Row row : rows) {
          ids.add(row.getUUID("id").toString());
        }
        return ReferenceIds.of(ids);
      });
  }

  /**
   * Ids in lower case, as a set and as a JSON array of strings for SQL parameters.
   */
  public record ReferenceIds(Set<String> ids, JsonArray json) {

    public static ReferenceIds of(Set<String> ids) {
      var lowerCaseIds = new HashSet<String>();
      ids.forEach(id -> lowerCaseIds.add(id.toLowerCase()));
      return new ReferenceIds(Set.copyOf(lowerCaseIds), new JsonArray(lowerCaseIds.stream().sorted().toList()));
    }
  }
}
