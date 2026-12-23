package griddemand

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.LongAdder

/** Request counts and latency histograms in the Prometheus text format. */
class Metrics {
    private data class Series(val route: String, val method: String, val status: Int)
    private class Histogram {
        val buckets = Array(BOUNDS_MS.size) { LongAdder() }
        val count = LongAdder()
        val totalNanos = LongAdder()
    }

    private val requests = ConcurrentHashMap<Series, LongAdder>()
    private val latency = ConcurrentHashMap<String, Histogram>()

    fun record(route: String, method: String, status: Int, nanos: Long) {
        requests.computeIfAbsent(Series(route, method, status)) { LongAdder() }.increment()
        val h = latency.computeIfAbsent(route) { Histogram() }
        val slot = BOUNDS_MS.indexOfFirst { nanos <= it * 1_000_000 }
        if (slot >= 0) h.buckets[slot].increment()
        h.count.increment()
        h.totalNanos.add(nanos)
    }

    fun render(): String = buildString {
        appendLine("# TYPE http_requests_total counter")
        requests.entries.sortedBy { it.key.toString() }.forEach { (s, n) ->
            appendLine("""http_requests_total{route="${s.route}",method="${s.method}",status="${s.status}"} ${n.sum()}""")
        }
        appendLine("# TYPE http_request_duration_seconds histogram")
        latency.entries.sortedBy { it.key }.forEach { (route, h) ->
            var cumulative = 0L
            BOUNDS_MS.forEachIndexed { i, ms ->
                cumulative += h.buckets[i].sum()
                appendLine("""http_request_duration_seconds_bucket{route="$route",le="${ms / 1000}"} $cumulative""")
            }
            appendLine("""http_request_duration_seconds_bucket{route="$route",le="+Inf"} ${h.count.sum()}""")
            appendLine("""http_request_duration_seconds_sum{route="$route"} ${h.totalNanos.sum() / 1e9}""")
            appendLine("""http_request_duration_seconds_count{route="$route"} ${h.count.sum()}""")
        }
    }

    private companion object {
        val BOUNDS_MS = doubleArrayOf(1.0, 2.5, 5.0, 10.0, 25.0, 50.0, 100.0, 250.0, 1000.0)
    }
}
