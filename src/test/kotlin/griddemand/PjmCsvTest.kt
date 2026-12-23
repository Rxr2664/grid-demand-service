package griddemand

import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class PjmCsvTest {
    private fun parse(vararg rows: String) = PjmCsv.parse(("Datetime,AEP_MW\n" + rows.joinToString("\n")).reader().buffered())
    private fun hours(vararg rows: String) = parse(*rows).readings.map { it.hourStart.toString() }

    @Test fun `timestamps mark the end of the hour and convert to UTC`() {
        assertEquals(listOf("2014-01-15T17:00:00Z"), hours("2014-01-15 13:00:00,15000.0")) // 12:00 EST
        assertEquals(listOf("2014-07-15T16:00:00Z"), hours("2014-07-15 13:00:00,15000.0")) // 12:00 EDT
    }

    @Test fun `midnight belongs to the previous day`() {
        assertEquals(listOf("2014-01-16T04:00:00Z"), hours("2014-01-16 00:00:00,15000.0"))
    }

    @Test fun `the repeated hour in November becomes two different hours`() {
        val parsed = parse("2014-11-02 01:00:00,13297.0", "2014-11-02 02:00:00,12994.0", "2014-11-02 02:00:00,13190.0", "2014-11-02 03:00:00,12835.0")
        assertEquals(
            listOf("2014-11-02T04:00:00Z", "2014-11-02T05:00:00Z", "2014-11-02T06:00:00Z", "2014-11-02T07:00:00Z"),
            parsed.readings.map { it.hourStart.toString() },
        )
        assertEquals(listOf(13297.0, 12994.0, 13190.0, 12835.0), parsed.readings.map { it.mw })
        assertEquals(0, parsed.rejectedCount)
    }

    @Test fun `hours stay consecutive across the March change`() {
        assertEquals(listOf("2014-03-09T06:00:00Z", "2014-03-09T07:00:00Z"), hours("2014-03-09 02:00:00,13140.0", "2014-03-09 04:00:00,13008.0"))
    }

    @Test fun `the skipped hour in March is rejected`() {
        assertEquals(mapOf(RejectReason.NONEXISTENT_LOCAL_TIME to 1), parse("2014-03-09 03:00:00,13000.0").rejected)
    }

    @Test fun `true duplicates are rejected, including a third copy of the repeated hour`() {
        val parsed = parse(
            "2014-01-15 13:00:00,1.0", "2014-01-15 13:00:00,2.0",
            "2014-11-02 02:00:00,3.0", "2014-11-02 02:00:00,4.0", "2014-11-02 02:00:00,5.0",
        )
        assertEquals(listOf(1.0, 3.0, 4.0), parsed.readings.map { it.mw })
        assertEquals(mapOf(RejectReason.DUPLICATE_HOUR to 2), parsed.rejected)
    }

    @Test fun `bad rows are counted by reason and do not stop the load`() {
        val parsed = parse("garbage", "2014-01-15 13:00:00,abc", "2014-01-15 13:00:00,NaN", "2014-01-15 14:00:00,0.0", "2014-01-15 15:00:00,-5", "", "2014-01-15 16:00:00,10.5")
        assertEquals(6, parsed.rowsRead)
        assertEquals(mapOf(RejectReason.MALFORMED to 3, RejectReason.NON_POSITIVE to 2), parsed.rejected)
        assertEquals(listOf(Reading(Instant.parse("2014-01-15T20:00:00Z"), 10.5)), parsed.readings)
    }

    @Test fun `a file without the expected header is refused`() {
        assertThrows(IllegalArgumentException::class.java) { PjmCsv.parse("a,b\n1,2".reader().buffered()) }
        assertThrows(IllegalArgumentException::class.java) { PjmCsv.parse("".reader().buffered()) }
    }
}
