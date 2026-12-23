package griddemand

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse.BodyHandlers
import java.time.Duration
import java.time.LocalDate
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import javax.sql.DataSource
import kotlin.random.Random

/**
 * Measures the running stack. The load generator shares the machine with the server and the database,
 * so treat the results as a comparison on one machine, not as production capacity.
 */
class Benchmark(db: DataSource, tokens: Tokens) {
    private val repo = DemandRepository(db)
    private val server = Api(repo, Ingestor(db), tokens).start(0)
    private val token = tokens.issue(Principal("bench", Role.VIEWER, null), Duration.ofHours(1))
    private val http = HttpClient.newHttpClient()

    fun run() {
        try {
            val random = Random(7)
            val start = LocalDate.of(2013, 7, 1)
            fun day() = start.plusDays(random.nextLong(0, 1400))
            val regions = listOf("AEP", "COMED", "DAYTON", "DEOK", "DOM", "DUQ", "EKPC", "FE", "PJME", "PJMW")

            println("HTTP, 8 concurrent clients")
            http("one week, hourly", 20_000) { day().let { "/v1/demand/${regions.random(random)}?from=${it}T00:00:00Z&to=${it.plusDays(7)}T00:00:00Z" } }
            http("one year, daily", 5_000) { day().let { "/v1/demand/${regions.random(random)}/daily?from=$it&to=${it.plusYears(1)}" } }
            http("top 3 peaks", 5_000) { "/v1/demand/${regions.random(random)}/peaks?top=3" }

            println("One year of daily totals, database call only, 1 client")
            val work = List(500) { regions.random(random) to day() }
            repeat(100) { i -> work[i].let { (r, d) -> repo.daily(r, d, d.plusYears(1)); repo.dailyFromHourly(r, d, d.plusYears(1)) } }
            report("from the rollup", work.map { (r, d) -> time { repo.daily(r, d, d.plusYears(1)) } })
            report("from hourly rows", work.map { (r, d) -> time { repo.dailyFromHourly(r, d, d.plusYears(1)) } })
        } finally {
            server.stop(0)
        }
    }

    private fun http(name: String, count: Int, path: () -> String) {
        val requests = List(count) {
            HttpRequest.newBuilder(URI("http://localhost:${server.address.port}${path()}")).header("Authorization", "Bearer $token").build()
        }
        Executors.newFixedThreadPool(8).use { pool ->
            fun send(batch: List<HttpRequest>) = pool.invokeAll(batch.map { Callable { time { check(http.send(it, BodyHandlers.ofByteArray()).statusCode() == 200) } } }).map { it.get() }
            send(requests.take(2_000)) // warm up the JIT and the page cache
            val began = System.nanoTime()
            val times = send(requests)
            report(name, times, count / ((System.nanoTime() - began) / 1e9))
        }
    }

    private inline fun time(block: () -> Unit): Long { val t = System.nanoTime(); block(); return System.nanoTime() - t }

    private fun report(name: String, nanos: List<Long>, perSecond: Double? = null) {
        val s = nanos.sorted()
        fun p(q: Double) = s[((s.size - 1) * q).toInt()] / 1e6
        println("  %-18s n=%-6d p50=%.2f ms  p95=%.2f ms  p99=%.2f ms%s".format(name, s.size, p(.5), p(.95), p(.99), perSecond?.let { "  %.0f req/s".format(it) }.orEmpty()))
    }
}
