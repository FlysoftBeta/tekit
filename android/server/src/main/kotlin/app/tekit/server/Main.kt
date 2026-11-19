package app.tekit.server

import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import kotlin.system.exitProcess

private const val DEFAULT_LISTEN = "0.0.0.0"
private const val DEFAULT_PORT = 8080
private const val USAGE = "usage: server --data <dir> [--listen <host>] [--port <port>]"

fun main(argv: Array<String>) {
    val args = try {
        parseArgs(argv)
    } catch (e: IllegalArgumentException) {
        System.err.println("error: ${e.message}")
        System.err.println(USAGE)
        exitProcess(2)
    }
    val config = loadOrFail { loadOrCreateConfig(args.dataDir, defaultPublicUrl(args.listen, args.port)) }
    val store = loadOrFail { ServerStore(args.dataDir) }
    val server = TekitServer(config, store)
    try {
        server.start(args.listen, args.port)
    } catch (e: IOException) {
        System.err.println("error: cannot listen on ${args.listen}:${args.port}: ${e.message}")
        exitProcess(1)
    }
    println("listening on http://${args.listen}:${server.port()}")
    println("public URL ${config.publicUrl}")
    println("data directory ${args.dataDir.toAbsolutePath()}")

    val stopped = CountDownLatch(1)
    Runtime.getRuntime().addShutdownHook(Thread { stopped.countDown() })
    stopped.await()
    server.stop()
}

private fun <T> loadOrFail(load: () -> T): T =
    try {
        load()
    } catch (e: IllegalArgumentException) {
        System.err.println("error: ${e.message}")
        exitProcess(1)
    }

private data class Args(val dataDir: Path, val listen: String, val port: Int)

private fun parseArgs(argv: Array<String>): Args {
    var dataDir: Path? = null
    var listen = DEFAULT_LISTEN
    var port = DEFAULT_PORT
    var index = 0
    while (index < argv.size) {
        when (val arg = argv[index]) {
            "--data" -> dataDir = Path.of(requireValue(argv, ++index, arg))
            "--listen" -> listen = requireValue(argv, ++index, arg)
            "--port" -> {
                val value = requireValue(argv, ++index, arg)
                port = value.toIntOrNull()?.takeIf { it in 0..65535 }
                    ?: throw IllegalArgumentException("invalid port: $value")
            }
            else -> throw IllegalArgumentException("unknown argument: $arg")
        }
        index++
    }
    return Args(requireNotNull(dataDir) { "missing --data" }, listen, port)
}

private fun requireValue(argv: Array<String>, index: Int, option: String): String {
    if (index >= argv.size) throw IllegalArgumentException("missing value for $option")
    return argv[index]
}

/** The URL the server advertises to devices when the config is first created. */
private fun defaultPublicUrl(listen: String, port: Int): String {
    val host = when (listen) {
        "0.0.0.0", "::", "[::]" -> "127.0.0.1"
        else -> listen
    }
    return if (host.contains(':')) "http://[$host]:$port" else "http://$host:$port"
}
