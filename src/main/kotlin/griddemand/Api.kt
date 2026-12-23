package griddemand

import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.concurrent.Executors
import org.slf4j.LoggerFactory

class ApiException(val status: Int, message: String) : RuntimeException(message)

private class Response(val status: Int, val contentType: String, val body: ByteArray)

private class Request(val exchange: HttpExchange, val region: String?, private val caller: Principal?) {
    val query: Map<String, String> = exchange.requestURI.rawQuery.orEmpty().split('&').filter { '=' in it }.associate {
        URLDecoder.decode(it.substringBefore('='), Charsets.UTF_8) to URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8)
    }
    val principal get() = checkNotNull(caller) { "route is public" }

    fun int(name: String, default: Int, range: IntRange): Int {
        val value = query[name]?.let { it.toIntOrNull() ?: throw ApiException(400, "$name must be a whole number") } ?: default
        if (value !in range) throw ApiException(400, "$name must be between ${range.first} and ${range.last}")
        return value
    }

    fun instant(name: String): Instant = parse(name, "an ISO-8601 instant such as 2018-01-01T00:00:00Z", Instant::parse)
    fun date(name: String): LocalDate = parse(name, "a date such as 2018-01-01") { LocalDate.parse(it) }

    private fun <T> parse(name: String, expected: String, parser: (String) -> T): T {
        val raw = query[name] ?: throw ApiException(400, "$name is required")
        return try {
            parser(raw)
        } catch (_: DateTimeParseException) {
            throw ApiException(400, "$name must be $expected")
        }
    }
}

private class Route(val method: String, val path: String, val role: Role?, val handle: (Request) -> Response) {
    private val parts = path.split('/')

    /** Returns null when the path does not match, otherwise the {region} value ("" when the path has none). */
    fun match(actual: List<String>): String? {
        if (actual.size != parts.size) return null
        var region = ""
        for ((want, got) in parts.zip(actual)) {
            if (want == "{region}") region = got else if (want != got) return null
        }
        return region
    }
}

class Api(
    private val repo: DemandRepository,
    private val ingestor: Ingestor,
    private val tokens: Tokens,
    private val maxUploadBytes: Int = 16 * 1024 * 1024,
) {
    private val log = LoggerFactory.getLogger(Api::class.java)
    private val json = ObjectMapper()
    private val metrics = Metrics()

    private val routes = listOf(
        Route("GET", "/health", null) { ok(mapOf("status" to if (repo.ping()) "ok" else "down")) },
        Route("GET", "/metrics", Role.OPERATOR) { Response(200, "text/plain; version=0.0.4", metrics.render().toByteArray()) },
        Route("GET", "/v1/regions", Role.VIEWER) { r -> ok(mapOf("regions" to repo.regions().filter(r.principal::canAccess))) },
        Route("GET", "/v1/demand/{region}", Role.VIEWER, ::hourly),
        Route("GET", "/v1/demand/{region}/daily", Role.VIEWER, ::daily),
        Route("GET", "/v1/demand/{region}/peaks", Role.VIEWER, ::peaks),
        Route("GET", "/v1/demand/{region}/quality", Role.VIEWER, ::quality),
        Route("POST", "/v1/ingest/{region}", Role.OPERATOR, ::ingest),
    )

    fun start(port: Int): HttpServer {
        val server = HttpServer.create(InetSocketAddress(port), 0)
        server.executor = Executors.newVirtualThreadPerTaskExecutor()
        server.createContext("/", ::serve)
        server.start()
        return server
    }

    private fun serve(exchange: HttpExchange) = exchange.use {
        val started = System.nanoTime()
        var label = "unmatched"
        val response = try {
            val segments = exchange.requestURI.path.split('/')
            val matches = routes.mapNotNull { route -> route.match(segments)?.let { route to it } }
            if (matches.isEmpty()) throw ApiException(404, "no such path")
            val (route, region) = matches.firstOrNull { it.first.method == exchange.requestMethod }
                ?: throw ApiException(405, "method not allowed")
            label = route.path
            val principal = route.role?.let { authorize(exchange, it, region) }
            route.handle(Request(exchange, region.ifEmpty { null }, principal))
        } catch (e: ApiException) {
            error(e.status, e.message!!)
        } catch (e: Exception) {
            log.error("{} {} failed", exchange.requestMethod, exchange.requestURI.path, e)
            error(500, "internal error")
        }
        exchange.responseHeaders["Content-Type"] = response.contentType
        if (response.status == 401) exchange.responseHeaders["WWW-Authenticate"] = "Bearer"
        exchange.sendResponseHeaders(response.status, response.body.size.toLong())
        exchange.responseBody.write(response.body)
        metrics.record(label, exchange.requestMethod.takeIf { it in setOf("GET", "POST") } ?: "OTHER", response.status, System.nanoTime() - started)
    }

    /** Checks the token, then the role, then the region. Region scope comes before any lookup, so a 403 reveals nothing. */
    private fun authorize(exchange: HttpExchange, needed: Role, region: String): Principal {
        val header = exchange.requestHeaders.getFirst("Authorization").orEmpty()
        val principal = if (header.startsWith("Bearer ")) tokens.verify(header.removePrefix("Bearer ").trim()) else null
        if (principal == null) throw ApiException(401, "a valid bearer token is required")
        if (principal.role < needed) throw ApiException(403, "requires the $needed role")
        if (region.isNotEmpty() && !principal.canAccess(region)) throw ApiException(403, "no access to this region")
        return principal
    }

    private fun hourly(r: Request): Response {
        val region = existing(r)
        val (from, to) = r.instant("from") to r.instant("to")
        if (!from.isBefore(to)) throw ApiException(400, "from must be before to")
        val limit = r.int("limit", 168, 1..5000)
        val rows = repo.hourly(region, from, to, limit + 1)
        val page = rows.take(limit)
        return ok(mapOf(
            "region" to region,
            "readings" to page.map { mapOf("hourStart" to it.hourStart.toString(), "mw" to it.mw) },
            // Pass this back as `from` to get the next page.
            "next" to rows.getOrNull(limit)?.hourStart?.toString(),
        ))
    }

    private fun daily(r: Request): Response {
        val region = existing(r)
        val (from, to) = r.date("from") to r.date("to")
        if (!from.isBefore(to)) throw ApiException(400, "from must be before to")
        if (from.plusYears(5).isBefore(to)) throw ApiException(400, "range must be 5 years or less")
        return ok(mapOf("region" to region, "days" to repo.daily(region, from, to).map {
            mapOf("day" to it.day.toString(), "hours" to it.hours, "minMw" to it.minMw, "avgMw" to it.avgMw, "peakMw" to it.peakMw)
        }))
    }

    private fun peaks(r: Request): Response {
        val region = existing(r)
        return ok(mapOf("region" to region, "peaks" to repo.peaks(region, r.int("top", 10, 1..100)).map {
            mapOf("hourStart" to it.hourStart.toString(), "mw" to it.mw)
        }))
    }

    private fun quality(r: Request): Response {
        val region = existing(r)
        val q = repo.quality(region) ?: throw ApiException(404, "no readings for this region")
        return ok(mapOf(
            "region" to region, "firstHour" to q.firstHour.toString(), "lastHour" to q.lastHour.toString(),
            "presentHours" to q.present, "missingHours" to q.missing,
            "gaps" to q.gaps.map { mapOf("from" to it.from.toString(), "missingHours" to it.missingHours) },
        ))
    }

    private fun ingest(r: Request): Response {
        val region = r.region!!
        if (!Ingestor.REGION.matches(region)) throw ApiException(400, "invalid region code")
        val body = readLimited(r.exchange.requestBody)
        val result = try {
            ingestor.ingest(region, body.inputStream().bufferedReader(), r.principal.subject)
        } catch (e: IllegalArgumentException) {
            throw ApiException(400, e.message ?: "invalid file")
        }
        return ok(mapOf(
            "region" to region, "rowsRead" to result.rowsRead, "inserted" to result.inserted,
            "updated" to result.updated, "unchanged" to result.unchanged, "rejected" to result.rejected.mapKeys { it.key.name },
        ))
    }

    private fun readLimited(input: InputStream): ByteArray {
        val bytes = input.readNBytes(maxUploadBytes + 1)
        if (bytes.size > maxUploadBytes) throw ApiException(413, "file is larger than $maxUploadBytes bytes")
        return bytes
    }

    private fun existing(r: Request): String =
        r.region!!.also { if (!repo.regionExists(it)) throw ApiException(404, "unknown region") }

    private fun ok(body: Any) = Response(200, "application/json", json.writeValueAsBytes(body))
    private fun error(status: Int, message: String) =
        Response(status, "application/json", json.writeValueAsBytes(mapOf("error" to message)))
}
