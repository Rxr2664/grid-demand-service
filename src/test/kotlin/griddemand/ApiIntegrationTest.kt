package griddemand

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import com.zaxxer.hikari.HikariDataSource
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse.BodyHandlers
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

/** Runs the real HTTP server against a real PostgreSQL database. TEST_DATABASE_URL must point at a throwaway database. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named = "TEST_DATABASE_URL", matches = ".+")
class ApiIntegrationTest {
    private val tokens = Tokens("test-secret-test-secret-test-secret")
    private val operator = Principal("ops", Role.OPERATOR, null)
    private val viewer = Principal("ana", Role.VIEWER, null)
    private val http = HttpClient.newHttpClient()
    private lateinit var db: HikariDataSource
    private lateinit var server: HttpServer

    @BeforeAll fun start() {
        db = Database.connect(System.getenv("TEST_DATABASE_URL"), System.getenv("DATABASE_USER") ?: "grid", System.getenv("DATABASE_PASSWORD") ?: "", 5)
        Database.migrate(db)
        Database.migrate(db) // running it again must be harmless
        server = Api(DemandRepository(db), Ingestor(db), tokens, maxUploadBytes = 200_000).start(0)
    }

    @AfterAll fun stop() { server.stop(0); db.close() }

    @BeforeEach fun clean() { db.connection.use { c -> c.createStatement().use { it.execute("TRUNCATE region, demand_hourly, demand_daily, ingest_run") } } }

    private class Reply(val status: Int, val text: String) { val json: JsonNode by lazy { ObjectMapper().readTree(text) } }

    private fun send(method: String, path: String, who: Principal? = viewer, body: String = ""): Reply {
        val request = HttpRequest.newBuilder(URI("http://localhost:${server.address.port}$path")).method(method, BodyPublishers.ofString(body))
        if (who != null) request.header("Authorization", "Bearer ${tokens.issue(who, Duration.ofMinutes(5))}")
        return http.send(request.build(), BodyHandlers.ofString()).let { Reply(it.statusCode(), it.body()) }
    }
    private fun get(path: String, who: Principal? = viewer) = send("GET", path, who)
    private fun load(region: String, csv: String) = send("POST", "/v1/ingest/$region", operator, csv)
    private fun count(sql: String) = db.connection.use { c -> c.createStatement().use { s -> s.executeQuery(sql).use { it.next(); it.getInt(1) } } }

    /** Hour-ending rows from 2014-01-01 01:00, with load rising 1 MW per hour. */
    private fun csv(hours: Int, base: Int = 1000, skip: Set<Int> = emptySet()): String {
        val f = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
        val first = LocalDateTime.of(2014, 1, 1, 1, 0)
        return "Datetime,X_MW\n" + (0 until hours).filter { it !in skip }.joinToString("\n") { "${f.format(first.plusHours(it.toLong()))},${base + it}.0" }
    }

    @Test fun `loading the same file twice changes nothing`() {
        val first = load("AEP", csv(48)).json
        assertEquals(listOf(48, 0, 0), listOf("inserted", "updated", "unchanged").map { first[it].asInt() })
        val second = load("AEP", csv(48)).json
        assertEquals(listOf(0, 0, 48), listOf("inserted", "updated", "unchanged").map { second[it].asInt() })
        assertEquals(48, count("SELECT count(*) FROM demand_hourly"))
        assertEquals(2, count("SELECT count(*) FROM ingest_run WHERE actor = 'ops'"))
    }

    @Test fun `a corrected value updates the reading and its daily rollup`() {
        load("AEP", csv(24))
        val fix = load("AEP", "Datetime,X_MW\n2014-01-01 13:00:00,9999.0").json
        assertEquals(listOf(0, 1), listOf("inserted", "updated").map { fix[it].asInt() })
        val day = get("/v1/demand/AEP/daily?from=2014-01-01&to=2014-01-02").json["days"].single()
        assertEquals(9999.0, day["peakMw"].asDouble())
        assertEquals(24, day["hours"].asInt())
    }

    @Test fun `the daily rollup matches the hourly rows`() {
        load("AEP", csv(24 * 30, skip = setOf(5, 100, 101)))
        val repo = DemandRepository(db)
        val (from, to) = LocalDate.of(2014, 1, 1) to LocalDate.of(2014, 2, 1)
        val rollup = repo.daily("AEP", from, to)
        assertEquals(30, rollup.size)
        assertEquals(repo.dailyFromHourly("AEP", from, to), rollup)
    }

    @Test fun `days with a clock change have 23 and 25 hours`() {
        val rows = { d: String, h: IntRange -> h.map { "$d %02d:00:00,100.0".format(it) } }
        load("AEP", (listOf("Datetime,X_MW") + rows("2014-03-09", 1..23).filter { "03:00:00" !in it } + "2014-03-10 00:00:00,100.0" +
            rows("2014-11-02", 1..2) + rows("2014-11-02", 2..23) + "2014-11-03 00:00:00,100.0").joinToString("\n"))
        assertEquals(23, get("/v1/demand/AEP/daily?from=2014-03-09&to=2014-03-10").json["days"].single()["hours"].asInt())
        assertEquals(25, get("/v1/demand/AEP/daily?from=2014-11-02&to=2014-11-03").json["days"].single()["hours"].asInt())
    }

    @Test fun `paging returns every reading once`() {
        load("AEP", csv(100))
        val seen = mutableListOf<String>()
        var from: String? = "2014-01-01T00:00:00Z"
        var pages = 0
        while (from != null) {
            val page = get("/v1/demand/AEP?from=$from&to=2015-01-01T00:00:00Z&limit=30").json
            seen += page["readings"].map { it["hourStart"].asText() }
            from = page["next"].takeUnless { it.isNull }?.asText()
            pages++
        }
        assertEquals(4, pages)
        assertEquals(100, seen.toSet().size); assertEquals(seen.sorted(), seen); assertEquals(100, seen.size)
    }

    @Test fun `quality reports missing hours`() {
        load("AEP", csv(48, skip = setOf(10, 20, 21)))
        val q = get("/v1/demand/AEP/quality").json
        assertEquals(45, q["presentHours"].asInt()); assertEquals(3, q["missingHours"].asInt())
        assertEquals(listOf("2014-01-01T15:00:00Z" to 1, "2014-01-02T01:00:00Z" to 2), q["gaps"].map { it["from"].asText() to it["missingHours"].asInt() })
    }

    @Test fun `peaks are returned highest first`() {
        load("AEP", csv(48))
        assertEquals(listOf(1047.0, 1046.0, 1045.0), get("/v1/demand/AEP/peaks?top=3").json["peaks"].map { it["mw"].asDouble() })
    }

    @Test fun `requests without a valid token get 401`() {
        assertEquals(401, get("/v1/regions", who = null).status)
        assertEquals(200, get("/health", who = null).status)
    }

    @Test fun `viewers cannot load data or read metrics`() {
        assertEquals(403, send("POST", "/v1/ingest/AEP", viewer, csv(1)).status)
        assertEquals(403, get("/metrics").status)
        assertEquals(0, count("SELECT count(*) FROM region"))
    }

    @Test fun `a region-scoped token sees only its regions`() {
        load("AEP", csv(24)); load("DOM", csv(24))
        val scoped = Principal("ana", Role.VIEWER, setOf("AEP"))
        assertEquals(listOf("AEP"), get("/v1/regions", scoped).json["regions"].map { it.asText() })
        assertEquals(200, get("/v1/demand/AEP/peaks", scoped).status)
        assertEquals(403, get("/v1/demand/DOM/peaks", scoped).status)
        assertEquals(403, get("/v1/demand/NOPE/peaks", scoped).status) // does not reveal whether a region exists
        assertEquals(403, send("POST", "/v1/ingest/DOM", scoped.copy(role = Role.OPERATOR), csv(1)).status)
    }

    @Test fun `bad input gets a 4xx with a reason`() {
        load("AEP", csv(24))
        assertEquals(400, get("/v1/demand/AEP").status)
        assertEquals(400, get("/v1/demand/AEP?from=yesterday&to=2015-01-01T00:00:00Z").status)
        assertEquals(400, get("/v1/demand/AEP?from=2015-01-01T00:00:00Z&to=2014-01-01T00:00:00Z").status)
        assertEquals(400, get("/v1/demand/AEP/peaks?top=0").status)
        assertEquals(400, get("/v1/demand/AEP/daily?from=2000-01-01&to=2015-01-01").status)
        assertEquals(404, get("/v1/demand/NOPE/peaks").status)
        assertEquals(404, get("/nothing").status)
        assertEquals(405, send("DELETE", "/v1/regions").status)
        assertEquals(400, load("AEP", "not,a,file").status)
        assertEquals(400, load("a'%3B--", csv(1)).status)
        assertEquals(413, load("AEP", "x".repeat(200_001)).status)
    }

    @Test fun `a failed load leaves nothing behind`() {
        load("AEP", csv(24))
        db.connection.use { c -> c.createStatement().use { it.execute("ALTER TABLE ingest_run ADD CONSTRAINT boom CHECK (rows_read <> 7)") } }
        try {
            assertEquals(500, load("AEP", csv(7, base = 5000)).status) // fails on the last statement of the transaction
        } finally {
            db.connection.use { c -> c.createStatement().use { it.execute("ALTER TABLE ingest_run DROP CONSTRAINT boom") } }
        }
        assertEquals(0, count("SELECT count(*) FROM demand_hourly WHERE mw >= 5000"))
        assertEquals(1023, count("SELECT peak_mw::int FROM demand_daily"))
    }

    @Test fun `parallel loads of one region do not corrupt it`() {
        Executors.newFixedThreadPool(4).use { pool ->
            val replies = pool.invokeAll(List(8) { i -> Callable { load("AEP", csv(200, base = 1000 + i)) } }).map { it.get() }
            assertTrue(replies.all { it.status == 200 }) { replies.joinToString { "${it.status} ${it.text}" } }
        }
        val repo = DemandRepository(db)
        val (from, to) = LocalDate.of(2014, 1, 1) to LocalDate.of(2014, 2, 1)
        assertEquals(200, count("SELECT count(*) FROM demand_hourly"))
        assertEquals(1, count("SELECT count(DISTINCT mw - extract(epoch FROM hour_start) / 3600) FROM demand_hourly")) // one whole file won
        assertEquals(repo.dailyFromHourly("AEP", from, to), repo.daily("AEP", from, to))
    }

    @Test fun `parallel loads of different hours all reach the rollup`() {
        load("AEP", csv(1))
        val rows = csv(240).lines()
        Executors.newFixedThreadPool(5).use { pool ->
            pool.invokeAll(rows.drop(1).map { row -> Callable { load("AEP", rows.first() + "\n" + row) } }).forEach { assertEquals(200, it.get().status) }
        }
        val days = get("/v1/demand/AEP/daily?from=2014-01-01&to=2014-01-11").json["days"]
        assertEquals(List(10) { 24 }, days.map { it["hours"].asInt() })
        assertEquals(List(10) { 1023.0 + 24 * it }, days.map { it["peakMw"].asDouble() })
    }

    @Test fun `metrics count requests by route`() {
        get("/v1/demand/NOPE/peaks")
        val text = get("/metrics", operator).text
        assertTrue(Regex("""http_requests_total\{route="/v1/demand/\{region}/peaks",method="GET",status="404"} \d+""").containsMatchIn(text)) { text }
    }
}
