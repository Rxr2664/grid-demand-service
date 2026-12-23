package griddemand

import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDate
import javax.sql.DataSource

data class DailyDemand(val day: LocalDate, val hours: Int, val minMw: Double, val avgMw: Double, val peakMw: Double)
data class Gap(val from: Instant, val missingHours: Int)
data class Quality(val firstHour: Instant, val lastHour: Instant, val present: Int, val missing: Int, val gaps: List<Gap>)

class DemandRepository(private val db: DataSource) {

    fun regions(): List<String> = query("SELECT code FROM region ORDER BY code", {}) { it.getString(1) }

    fun regionExists(region: String): Boolean =
        query("SELECT 1 FROM region WHERE code = ?", { setString(1, region) }) { true }.isNotEmpty()

    /** Readings with from <= hour_start < to, oldest first. */
    fun hourly(region: String, from: Instant, to: Instant, limit: Int): List<Reading> = query(
        """SELECT hour_start, mw FROM demand_hourly
           WHERE region = ? AND hour_start >= ? AND hour_start < ? ORDER BY hour_start LIMIT ?""",
        { setString(1, region); setTimestamp(2, Timestamp.from(from)); setTimestamp(3, Timestamp.from(to)); setInt(4, limit) },
    ) { Reading(it.getTimestamp(1).toInstant(), it.getDouble(2)) }

    /** Daily rollup with from <= day < to. */
    fun daily(region: String, from: LocalDate, to: LocalDate): List<DailyDemand> = query(
        """SELECT day, hours, min_mw, avg_mw, peak_mw FROM demand_daily
           WHERE region = ? AND day >= ? AND day < ? ORDER BY day""",
        { setString(1, region); setObject(2, from); setObject(3, to) }, ::dailyRow,
    )

    /** The same answer as [daily], computed from hourly rows. Used to check and benchmark the rollup. */
    fun dailyFromHourly(region: String, from: LocalDate, to: LocalDate): List<DailyDemand> = query(
        """SELECT (hour_start AT TIME ZONE 'America/New_York')::date AS day, count(*), min(mw), avg(mw), max(mw)
           FROM demand_hourly WHERE region = ? AND hour_start >= ? AND hour_start < ? GROUP BY day ORDER BY day""",
        {
            setString(1, region)
            setTimestamp(2, Timestamp.from(from.atStartOfDay(PjmCsv.ZONE).toInstant()))
            setTimestamp(3, Timestamp.from(to.atStartOfDay(PjmCsv.ZONE).toInstant()))
        }, ::dailyRow,
    )

    fun peaks(region: String, top: Int): List<Reading> = query(
        "SELECT hour_start, mw FROM demand_hourly WHERE region = ? ORDER BY mw DESC, hour_start LIMIT ?",
        { setString(1, region); setInt(2, top) },
    ) { Reading(it.getTimestamp(1).toInstant(), it.getDouble(2)) }

    /** Finds hours with no reading between the first and last hour on record. */
    fun quality(region: String): Quality? {
        val gaps = query(
            """SELECT prev + interval '1 hour', (extract(epoch FROM hour_start - prev) / 3600)::int - 1
               FROM (SELECT hour_start, lag(hour_start) OVER (ORDER BY hour_start) AS prev
                     FROM demand_hourly WHERE region = ?) h
               WHERE hour_start - prev > interval '1 hour' ORDER BY 1""",
            { setString(1, region) },
        ) { Gap(it.getTimestamp(1).toInstant(), it.getInt(2)) }
        return query(
            "SELECT min(hour_start), max(hour_start), count(*) FROM demand_hourly WHERE region = ? HAVING count(*) > 0",
            { setString(1, region) },
        ) {
            Quality(it.getTimestamp(1).toInstant(), it.getTimestamp(2).toInstant(), it.getInt(3), gaps.sumOf(Gap::missingHours), gaps)
        }.firstOrNull()
    }

    fun ping(): Boolean = query("SELECT 1", {}) { true }.single()

    private fun dailyRow(rs: ResultSet) = DailyDemand(
        rs.getObject(1, LocalDate::class.java), rs.getInt(2), rs.getDouble(3), rs.getDouble(4), rs.getDouble(5),
    )

    private fun <T> query(sql: String, bind: PreparedStatement.() -> Unit, row: (ResultSet) -> T): List<T> =
        db.connection.use { c ->
            c.prepareStatement(sql).use { ps ->
                ps.bind()
                ps.executeQuery().use { rs -> buildList { while (rs.next()) add(row(rs)) } }
            }
        }
}
