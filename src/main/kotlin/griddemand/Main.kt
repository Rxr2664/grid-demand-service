package griddemand

import java.io.File
import java.time.Duration
import kotlin.system.exitProcess
import kotlin.system.measureTimeMillis

private const val USAGE = """usage:
  serve                                  start the API on PORT (default 8080)
  ingest <dir>                           load every <REGION>_hourly.csv in a directory
  token <VIEWER|OPERATOR> [REGION,...]   print a one-hour token for local testing
  bench                                  measure query latency against the loaded data"""

fun main(args: Array<String>) {
    // Without this the JDK server can hold small keep-alive responses for about 40 ms (Nagle + delayed ACK).
    System.setProperty("sun.net.httpserver.nodelay", "true")
    when (args.firstOrNull()) {
        "serve" -> serve()
        "ingest" -> ingest(File(args.getOrNull(1) ?: usage()))
        "token" -> token(args)
        "bench" -> database().use { Benchmark(it, Tokens(env("JWT_SECRET"))).run() }
        else -> usage()
    }
}

private fun serve() {
    val db = database()
    val port = env("PORT", "8080").toInt()
    val server = Api(DemandRepository(db), Ingestor(db), Tokens(env("JWT_SECRET"))).start(port)
    Runtime.getRuntime().addShutdownHook(Thread { server.stop(5); db.close() })
    println("listening on $port")
}

private fun ingest(dir: File) = database().use { db ->
    val files = dir.listFiles { f -> f.name.endsWith("_hourly.csv") }.orEmpty().sortedBy { it.name }
    if (files.isEmpty()) error("no *_hourly.csv files in $dir")
    val ingestor = Ingestor(db)
    var rows = 0
    val ms = measureTimeMillis {
        for (file in files) {
            val region = file.name.removeSuffix("_hourly.csv").uppercase()
            val r = file.bufferedReader().use { ingestor.ingest(region, it, actor = "cli") }
            rows += r.rowsRead
            println("%-9s read=%d inserted=%d updated=%d unchanged=%d rejected=%s".format(region, r.rowsRead, r.inserted, r.updated, r.unchanged, r.rejected))
        }
    }
    println("%d rows from %d files in %.1f s (%,.0f rows/s)".format(rows, files.size, ms / 1000.0, rows * 1000.0 / ms))
}

private fun token(args: Array<String>) {
    val role = Role.entries.firstOrNull { it.name == args.getOrNull(1) } ?: usage()
    println(Tokens(env("JWT_SECRET")).issue(Principal("local-dev", role, args.getOrNull(2)?.split(',')?.toSet()), Duration.ofHours(1)))
}

private fun database() = Database.connect(
    env("DATABASE_URL", "jdbc:postgresql://localhost:5432/grid"), env("DATABASE_USER", "grid"), env("DATABASE_PASSWORD"),
    env("DATABASE_POOL", "10").toInt(),
).also(Database::migrate)

private fun env(name: String, default: String? = null): String =
    System.getenv(name) ?: default ?: run { System.err.println("$name is not set"); exitProcess(2) }

private fun usage(): Nothing { System.err.println(USAGE); exitProcess(2) }
