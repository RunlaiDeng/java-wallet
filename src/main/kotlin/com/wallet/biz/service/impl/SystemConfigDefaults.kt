package com.wallet.biz.service.impl

import com.wallet.biz.dict.SysConfigKey
import com.zaxxer.hikari.HikariDataSource
import org.springframework.stereotype.Component
import java.sql.Connection
import javax.sql.DataSource

/** Initialize missing legacy defaults atomically across wallet instances sharing one MySQL schema. */
@Component
class SystemConfigDefaults(private val dataSource: DataSource) {
    private companion object {
        // H2 is the local, in-process test/development database, not a shared production store.
        val devLock = Any()
        val knownKeys = SysConfigKey.entries.mapTo(hashSetOf()) { it.name }
    }

    fun snapshot(): Map<String, String> = dataSource.connection.use { connection ->
        when (connection.metaData.databaseProductName) {
            "MySQL" -> mysqlSnapshot(connection)
            "H2" -> synchronized(devLock) { transactionalSnapshot(connection) }
            else -> error("System configuration initialization requires MySQL or local H2")
        }
    }

    private fun mysqlSnapshot(connection: Connection): Map<String, String> {
        // MySQL named locks are server-wide and connection-owned; derive a
        // distinct name from the selected schema, without publishing its name.
        val lock = connection.createStatement().use { statement ->
            statement.executeQuery("SELECT CONCAT('java-wallet-defaults:', LEFT(SHA2(DATABASE(),256),40))").use { rows ->
                check(rows.next()) { "Cannot identify configuration schema" }
                checkNotNull(rows.getString(1)) { "No configuration schema selected" }
            }
        }
        try {
            check(lockResult(connection, "SELECT GET_LOCK(?,30)", lock)) {
                "Timed out acquiring system configuration initialization lock"
            }
        } catch (failure: Throwable) {
            // A lost response may leave a lock held by the physical connection.
            discard(connection, failure)
            throw failure
        }
        var original: Throwable? = null
        try {
            return transactionalSnapshot(connection)
        } catch (failure: Throwable) {
            original = failure
            throw failure
        } finally {
            try {
                // Release only after commit or rollback has finished. A second
                // process then reads the committed defaults, never the old view.
                check(lockResult(connection, "SELECT RELEASE_LOCK(?)", lock)) {
                    "Failed to release system configuration initialization lock"
                }
            } catch (failure: Throwable) {
                discard(connection, failure)
                if (original == null) throw failure else original.addSuppressed(failure)
            }
        }
    }

    private fun lockResult(connection: Connection, sql: String, lock: String): Boolean =
        connection.prepareStatement(sql).use { statement ->
            statement.setString(1, lock)
            statement.executeQuery().use { rows -> rows.next() && rows.getInt(1) == 1 && !rows.wasNull() }
        }

    private fun transactionalSnapshot(connection: Connection): Map<String, String> = try {
        connection.autoCommit = false
        val values = LinkedHashMap<String, String?>()
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT config_key, config_value FROM config ORDER BY id").use { rows ->
                while (rows.next()) {
                    val key = rows.getString(1) ?: continue
                    val value = rows.getString(2)
                    // Old installations may contain duplicate rows from the
                    // former racy seeding. Do not choose conflicting policy
                    // values or silently delete/rewrite historical records.
                    check(key !in knownKeys || !values.containsKey(key) || values[key] == value) {
                        "Conflicting rows for system configuration key $key; reconcile the stored rows before continuing"
                    }
                    values[key] = value
                }
            }
        }
        val missing = SysConfigKey.entries.filterNot { values.containsKey(it.name) }
        if (missing.isNotEmpty()) {
            connection.prepareStatement("INSERT INTO config(config_key,config_value,description,config_group) VALUES (?,?,?,?)").use { statement ->
                for (key in missing) {
                    statement.setString(1, key.name)
                    statement.setString(2, key.defaultValue)
                    statement.setString(3, key.description)
                    statement.setString(4, key.group)
                    statement.addBatch()
                    values[key.name] = key.defaultValue
                }
                statement.executeBatch()
            }
        }
        connection.commit()
        // A stored NULL is not a missing row; preserve it in the DB and expose
        // the same empty runtime value as the legacy getter, not another row.
        values.mapValues { (_, value) -> value ?: "" }
    } catch (failure: Throwable) {
        try {
            connection.rollback()
        } catch (rollback: Throwable) {
            failure.addSuppressed(rollback)
            discard(connection, failure)
        }
        throw failure
    }

    private fun discard(connection: Connection, failure: Throwable) {
        try {
            if (dataSource is HikariDataSource) dataSource.evictConnection(connection)
            else connection.abort { it.run() }
        } catch (discard: Throwable) {
            failure.addSuppressed(discard)
        }
    }
}
