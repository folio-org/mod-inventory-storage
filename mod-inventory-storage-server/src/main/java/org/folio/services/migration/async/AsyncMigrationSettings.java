package org.folio.services.migration.async;

import org.apache.logging.log4j.LogManager;
import org.folio.utils.Environment;

/**
 * Settings of the async migrations, read from environment variables or system properties.
 *
 * @param consumerConcurrency maximum number of records processed at the same time by one consumer
 * @param autoStartMaxAttempts maximum number of automatic starts of one migration
 * @param jobStatusCacheSeconds how long the consumer caches the job status read from the database
 */
public record AsyncMigrationSettings(int consumerConcurrency, int autoStartMaxAttempts, int jobStatusCacheSeconds) {

  public static final String CONSUMER_CONCURRENCY = "ASYNC_MIGRATION_CONSUMER_CONCURRENCY";
  public static final String AUTO_START_MAX_ATTEMPTS = "ASYNC_MIGRATION_AUTO_START_MAX_ATTEMPTS";
  public static final String JOB_STATUS_CACHE_SECONDS = "ASYNC_MIGRATION_JOB_STATUS_CACHE_SECONDS";

  public static AsyncMigrationSettings fromEnvironment() {
    return new AsyncMigrationSettings(
      readInt(CONSUMER_CONCURRENCY, 5, 1),
      readInt(AUTO_START_MAX_ATTEMPTS, 3, 0),
      readInt(JOB_STATUS_CACHE_SECONDS, 30, 0));
  }

  private static int readInt(String name, int defaultValue, int minValue) {
    var value = Environment.getValue(name);
    if (value == null || value.isBlank()) {
      return defaultValue;
    }
    try {
      var parsed = Integer.parseInt(value.trim());
      if (parsed >= minValue) {
        return parsed;
      }
    } catch (NumberFormatException e) {
      // fall through to the default value
    }
    LogManager.getLogger(AsyncMigrationSettings.class)
      .warn("Invalid value of {}, using default {}", name, defaultValue);
    return defaultValue;
  }
}
