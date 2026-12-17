package org.folio.services.migration.async;

import io.vertx.core.Future;
import io.vertx.sqlclient.Tuple;
import org.folio.rest.persist.Conn;

/**
 * Transaction-level Postgres advisory locks of the async migrations. A lock is released automatically
 * when the transaction ends or the connection is closed, so a lock held by a dead module instance never stays.
 */
final class AsyncMigrationLocks {

  private static final String TRY_LOCK_SQL =
    "SELECT pg_try_advisory_xact_lock(hashtext('mod-inventory-storage.async-migration'), hashtext($1)) AS locked";

  private AsyncMigrationLocks() {
  }

  /**
   * Key of the lock held by the publishing transaction of a migration.
   */
  static String publishingKey(String schemaName, String migrationName) {
    return schemaName + ":publishing:" + migrationName;
  }

  /**
   * Key of the lock held by the check of automatically started migrations on module start.
   */
  static String startupCheckKey(String schemaName) {
    return schemaName + ":startup-check";
  }

  static Future<Boolean> tryLock(Conn conn, String key) {
    return conn.execute(TRY_LOCK_SQL, Tuple.of(key))
      .map(rows -> rows.iterator().next().getBoolean("locked"));
  }
}
