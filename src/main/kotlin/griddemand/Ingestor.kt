package griddemand

import java.io.BufferedReader
import java.io.StringReader
import java.sql.Connection
import java.sql.Timestamp
import javax.sql.DataSource
import org.postgresql.PGConnection

data class IngestResult(
    val region: String,
    val rowsRead: Int,
    val inserted: Int,
    val updated: Int,
    val unchanged: Int,
    val rejected: Map<RejectReason, Int>,
)

/**
 * Loads one region's file. Everything happens in a single transaction, so readers never see
 * hourly rows without their daily rollup, and a failed load leaves nothing behind.
 * Loading the same file twice changes nothing.
 */
class Ingestor(private val db: DataSource) {

    fun ingest(region: String, csv: BufferedReader, actor: String): IngestResult {
        require(REGION.matches(region)) { "invalid region code" }
        val parsed = PjmCsv.parse(csv)

        return db.transaction { c ->
            // Two loads of the same region would race on the rollup, so take them one at a time.
            c.prepareStatement("SELECT pg_advisory_xact_lock(hashtext(?))").use { it.setString(1, region); it.execute() }
            c.prepareStatement("INSERT INTO region (code) VALUES (?) ON CONFLICT DO NOTHING").use {
                it.setString(1, region); it.executeUpdate()
            }
            copyToStaging(c, parsed.readings)
            val (inserted, updated) = upsert(c, region)
            if (inserted + updated > 0) refreshDaily(c, region)

            val result = IngestResult(
                region, parsed.rowsRead, inserted, updated,
                unchanged = parsed.readings.size - inserted - updated, rejected = parsed.rejected,
            )
            record(c, result, parsed.rejectedCount, actor)
            result
        }
    }

    private fun copyToStaging(c: Connection, readings: List<Reading>) {
        c.createStatement().use {
            it.execute("CREATE TEMP TABLE staging (hour_start timestamptz, mw double precision) ON COMMIT DROP")
        }
        val text = buildString(readings.size * 32) {
            for (r in readings) append(r.hourStart).append('\t').append(r.mw).append('\n')
        }
        c.unwrap(PGConnection::class.java).copyAPI.copyIn("COPY staging FROM STDIN", StringReader(text))
        c.createStatement().use { it.execute("ANALYZE staging") }
    }

    private fun upsert(c: Connection, region: String): Pair<Int, Int> {
        // xmax = 0 marks a freshly inserted row. The WHERE clause skips rows whose value did not change.
        val sql = """
            WITH written AS (
                INSERT INTO demand_hourly AS d (region, hour_start, mw)
                SELECT ?, hour_start, mw FROM staging ORDER BY hour_start
                ON CONFLICT (region, hour_start) DO UPDATE SET mw = EXCLUDED.mw
                WHERE d.mw IS DISTINCT FROM EXCLUDED.mw
                RETURNING (xmax = 0) AS inserted
            )
            SELECT count(*) FILTER (WHERE inserted), count(*) FILTER (WHERE NOT inserted) FROM written
        """
        c.prepareStatement(sql).use { ps ->
            ps.setString(1, region)
            ps.executeQuery().use { rs -> rs.next(); return rs.getInt(1) to rs.getInt(2) }
        }
    }

    /** Rebuilds the rollup for the range of local days covered by the staged rows. */
    private fun refreshDaily(c: Connection, region: String) {
        val sql = """
            INSERT INTO demand_daily (region, day, hours, min_mw, avg_mw, peak_mw)
            SELECT region, (hour_start AT TIME ZONE 'America/New_York')::date AS day,
                   count(*), min(mw), avg(mw), max(mw)
            FROM demand_hourly
            WHERE region = ? AND hour_start >= ? AND hour_start < ?
            GROUP BY region, day
            ON CONFLICT (region, day) DO UPDATE SET hours = EXCLUDED.hours, min_mw = EXCLUDED.min_mw,
                avg_mw = EXCLUDED.avg_mw, peak_mw = EXCLUDED.peak_mw
        """
        val (first, last) = c.createStatement().use { s ->
            s.executeQuery("SELECT min(hour_start), max(hour_start) FROM staging").use { rs ->
                rs.next(); rs.getTimestamp(1).toInstant() to rs.getTimestamp(2).toInstant()
            }
        }
        val from = first.atZone(PjmCsv.ZONE).toLocalDate().atStartOfDay(PjmCsv.ZONE).toInstant()
        val until = last.atZone(PjmCsv.ZONE).toLocalDate().plusDays(1).atStartOfDay(PjmCsv.ZONE).toInstant()
        c.prepareStatement(sql).use {
            it.setString(1, region)
            it.setTimestamp(2, Timestamp.from(from))
            it.setTimestamp(3, Timestamp.from(until))
            it.executeUpdate()
        }
    }

    private fun record(c: Connection, r: IngestResult, rejected: Int, actor: String) {
        val sql = """INSERT INTO ingest_run (region, actor, rows_read, inserted, updated, unchanged, rejected)
                     VALUES (?, ?, ?, ?, ?, ?, ?)"""
        c.prepareStatement(sql).use {
            it.setString(1, r.region); it.setString(2, actor); it.setInt(3, r.rowsRead)
            it.setInt(4, r.inserted); it.setInt(5, r.updated); it.setInt(6, r.unchanged); it.setInt(7, rejected)
            it.executeUpdate()
        }
    }

    companion object {
        val REGION = Regex("^[A-Z][A-Z0-9_]{1,15}$")
    }
}
