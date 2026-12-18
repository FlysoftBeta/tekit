package app.tekit.daemon.install

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class UninstallOperationTest {
    @Test
    fun removesTheWhitelistUninstallsAndRefreshesTheCatalogue() {
        val events = mutableListOf<String>()
        val operation = UninstallOperation(
            removeWhitelist = { packageName -> events += "whitelist:$packageName" },
            uninstall = { packageName -> events += "uninstall:$packageName" },
            refresh = { events += "refresh" },
        )

        operation.run(PACKAGE)

        assertEquals(
            listOf("whitelist:$PACKAGE", "uninstall:$PACKAGE", "refresh"),
            events,
        )
    }

    @Test
    fun aFailedUninstallStopsBeforeTheRefresh() {
        val events = mutableListOf<String>()
        val operation = UninstallOperation(
            removeWhitelist = { packageName -> events += "whitelist:$packageName" },
            uninstall = { packageName ->
                events += "uninstall:$packageName"
                throw RpcException(ErrorCode.INTERNAL, "uninstall failed")
            },
            refresh = { events += "refresh" },
        )

        val failure = assertThrows(RpcException::class.java) { operation.run(PACKAGE) }

        assertEquals(ErrorCode.INTERNAL, failure.code)
        assertEquals(listOf("whitelist:$PACKAGE", "uninstall:$PACKAGE"), events)
    }

    private companion object {
        const val PACKAGE = "com.example.app"
    }
}
