package griddemand

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import java.sql.Connection
import javax.sql.DataSource

object Database {
    fun connect(url: String, user: String, password: String, poolSize: Int): HikariDataSource =
        HikariDataSource(HikariConfig().apply {
            jdbcUrl = url
            username = user
            this.password = password
            maximumPoolSize = poolSize
            connectionTimeout = 5_000
            poolName = "grid"
        })

    /** Creates any missing tables and indexes. Safe to run on every start. */
    fun migrate(db: DataSource) {
        val sql = checkNotNull(javaClass.getResource("/db/schema.sql")) { "schema.sql missing" }.readText()
        db.connection.use { c -> c.createStatement().use { it.execute(sql) } }
    }
}

/** Runs [block] in one transaction: commit on success, roll back on any failure. */
fun <T> DataSource.transaction(block: (Connection) -> T): T = connection.use { c ->
    c.autoCommit = false
    try {
        block(c).also { c.commit() }
    } catch (e: Throwable) {
        c.rollback()
        throw e
    } finally {
        c.autoCommit = true
    }
}
