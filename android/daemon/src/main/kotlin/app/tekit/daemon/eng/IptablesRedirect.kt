package app.tekit.daemon.eng

import android.util.Log
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.io.Closeable
import java.io.IOException
import java.nio.charset.StandardCharsets

/**
 * Precise OUTPUT nat REDIRECT rules for the boot network. Rules are added with an exact argument
 * list and removed with the same list; nothing is flushed. A rule left behind by a crashed eng is
 * removed before the replacement is added, so a restart does not stack redirects.
 */
internal class IptablesRedirect(
    private val port: Int,
    private val uids: List<Int>,
    ipv6: Boolean,
) : Closeable {
    private data class Rule(val binary: String, val uid: Int)

    private val rules = mutableListOf<Rule>()
    private val binaries = if (ipv6) listOf(IPV4, IPV6) else listOf(IPV4)

    fun add() {
        try {
            for (uid in uids) {
                for (binary in binaries) {
                    val rule = Rule(binary, uid)
                    removeStale(rule)
                    val result = execute(rule, "-A")
                    if (result.status != 0) {
                        throw RpcException(
                            ErrorCode.IO_ERROR,
                            "${command(rule, "-A").joinToString(" ")} exited with ${result.status}: ${result.output.trim()}",
                        )
                    }
                    rules += rule
                }
            }
        } catch (failure: RpcException) {
            try {
                close()
            } catch (cleanupFailure: RpcException) {
                Log.e(engLogTag, "Could not remove partly added redirect rules", cleanupFailure)
            }
            throw failure
        }
    }

    override fun close() {
        val failures = mutableListOf<String>()
        for (rule in rules.asReversed()) {
            val result = execute(rule, "-D")
            if (result.status != 0) {
                failures += "${rule.binary} rule removal exited with ${result.status}: ${result.output.trim()}"
            }
        }
        rules.clear()
        if (failures.isNotEmpty()) {
            throw RpcException(ErrorCode.IO_ERROR, failures.joinToString("; "))
        }
    }

    private fun removeStale(rule: Rule) {
        // A previous eng may have died before its close hook ran.
        repeat(MAX_STALE_RULES) {
            if (execute(rule, "-C").status != 0) return
            if (execute(rule, "-D").status != 0) return
        }
    }

    private data class Result(val status: Int, val output: String)

    private fun execute(rule: Rule, operation: String): Result {
        val command = command(rule, operation)
        val process = try {
            ProcessBuilder(command).redirectErrorStream(true).start()
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.IO_ERROR, "could not run ${rule.binary}: ${failure.message}", failure)
        }
        val output = try {
            process.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.IO_ERROR, "could not read ${rule.binary} output", failure)
        }
        val status = try {
            process.waitFor()
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            throw RpcException(ErrorCode.INTERNAL, "interrupted while running ${rule.binary}", failure)
        }
        return Result(status, output)
    }

    private fun command(rule: Rule, operation: String): List<String> =
        listOf(rule.binary, "-t", "nat", operation, "OUTPUT") +
            listOf("-m", "owner", "--uid-owner", rule.uid.toString()) +
            listOf("-p", "tcp", "-m", "multiport", "--dports", PORTS) +
            listOf("-j", "REDIRECT", "--to-ports", port.toString())

    private companion object {
        const val PORTS = "80,443"
        const val MAX_STALE_RULES = 8
        const val IPV4 = "/system/bin/iptables"
        const val IPV6 = "/system/bin/ip6tables"
    }
}
