package app.tekit.e2e

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import app.tekit.Connection
import app.tekit.EngConnection
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.NodeIds
import app.tekit.protocol.NodeState
import app.tekit.protocol.PackageParams
import app.tekit.protocol.RpcException
import app.tekit.protocol.TopologySnapshot
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.fail

internal const val APP = "app.tekit"
internal const val DEMO_PATH = "/data/data/app.tekit/files/tekit-demo.txt"
internal val appPackage = PackageParams(APP)
internal val privId = NodeIds.priv(APP)
internal val instrumentation get() = InstrumentationRegistry.getInstrumentation()
internal val appContext get() = instrumentation.targetContext

internal suspend fun topology(
    matches: (TopologySnapshot) -> Boolean = { true },
): TopologySnapshot = withTimeoutOrNull(12_000) {
    EngConnection.state.first {
        it.connection is Connection.Connected && it.topology?.let(matches) == true
    }.topology!!
} ?: error("Expected eng topology update; last state: ${EngConnection.state.value}")

internal fun TopologySnapshot.node(id: String) = nodes.single { it.id == id }

internal fun TopologySnapshot.hasState(id: String, expected: NodeState) =
    nodes.any { it.id == id && it.state == expected }

internal suspend fun expectRpcError(expected: ErrorCode, action: suspend () -> Unit) {
    try {
        action()
        fail("Expected RPC error $expected")
    } catch (error: RpcException) {
        assertEquals(error.message, expected, error.code)
        evidence("${error.code}: ${error.message}")
    }
}

internal fun evidence(message: String) {
    instrumentation.sendStatus(2, Bundle().apply { putString("e2e", message) })
}

internal suspend fun hostCheck(phase: String) {
    val ready = appContext.cacheDir.resolve("e2e-$phase-ready")
    val resume = appContext.cacheDir.resolve("e2e-$phase-resume")
    check(ready.createNewFile()) { "Stale host checkpoint $phase" }
    try {
        check(withTimeoutOrNull(60_000) {
            while (!resume.isFile) delay(100)
            true
        } == true) { "Host did not complete checkpoint $phase" }
    } finally {
        ready.delete()
        resume.delete()
    }
}
