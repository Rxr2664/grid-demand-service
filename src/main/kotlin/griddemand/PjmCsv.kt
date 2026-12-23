package griddemand

import java.io.BufferedReader
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/** One hourly reading. [hourStart] is the beginning of the hour the reading covers. */
data class Reading(val hourStart: Instant, val mw: Double)

enum class RejectReason { MALFORMED, NON_POSITIVE, NONEXISTENT_LOCAL_TIME, DUPLICATE_HOUR }

data class ParsedFile(val rowsRead: Int, val readings: List<Reading>, val rejected: Map<RejectReason, Int>) {
    val rejectedCount get() = rejected.values.sum()
}

/**
 * Parses PJM hourly load exports: `Datetime,<REGION>_MW` with rows such as `2014-11-02 02:00:00,12994.0`.
 *
 * Timestamps are US Eastern wall-clock times that mark the END of each hour. Two details follow:
 *  - Subtract one hour before converting to UTC. Otherwise every reading is shifted, and the hour
 *    that is missing in March does not line up with the daylight-saving change.
 *  - In November one wall-clock hour happens twice. The first row seen is daylight time and the
 *    second is standard time. Keying on the wall-clock value would silently drop one of them.
 */
object PjmCsv {
    val ZONE: ZoneId = ZoneId.of("America/New_York")
    private val FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

    fun parse(reader: BufferedReader): ParsedFile {
        val header = reader.readLine()?.removePrefix("\uFEFF")?.trim()
        require(header != null && header.startsWith("Datetime,")) { "expected a header starting with 'Datetime,'" }

        val seen = HashSet<Instant>()
        val readings = ArrayList<Reading>()
        val rejected = HashMap<RejectReason, Int>()
        var rows = 0

        reader.forEachLine { line ->
            if (line.isBlank()) return@forEachLine
            rows++
            val reason = accept(line, seen, readings)
            if (reason != null) rejected.merge(reason, 1, Int::plus)
        }
        return ParsedFile(rows, readings, rejected)
    }

    private fun accept(line: String, seen: MutableSet<Instant>, out: MutableList<Reading>): RejectReason? {
        val fields = line.split(',')
        if (fields.size != 2) return RejectReason.MALFORMED
        val hourEnding = try {
            LocalDateTime.parse(fields[0].trim(), FORMAT)
        } catch (_: DateTimeParseException) {
            return RejectReason.MALFORMED
        }
        val mw = fields[1].trim().toDoubleOrNull()?.takeIf { it.isFinite() } ?: return RejectReason.MALFORMED
        if (mw <= 0.0) return RejectReason.NON_POSITIVE

        val hourStart = hourEnding.minusHours(1)
        // Two offsets when the hour repeats (daylight first), none when it was skipped, otherwise one.
        val offsets = ZONE.rules.getValidOffsets(hourStart)
        if (offsets.isEmpty()) return RejectReason.NONEXISTENT_LOCAL_TIME
        val instant = offsets.map { hourStart.toInstant(it) }.firstOrNull { it !in seen }
            ?: return RejectReason.DUPLICATE_HOUR
        seen += instant
        out += Reading(instant, mw)
        return null
    }
}
