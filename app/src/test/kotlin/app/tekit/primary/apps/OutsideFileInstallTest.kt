package app.tekit.primary.apps

import app.tekit.primary.PrimaryState
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmInstalled
import app.tekit.protocol.RpcException
import app.tekit.state.AppState
import app.tekit.state.AppStateCodec
import app.tekit.state.AppStateStore
import app.tekit.state.InstallClaim
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OutsideFileInstallTest {
    @get:Rule val temp = TemporaryFolder()

    private val stateFile get() = temp.root.resolve(AppStateStore.FILE_NAME)
    private val claim = InstallClaim("example.app", 2, 1L)
    private val saved = AppState(mdmScope = listOf(claim.packageName), installClaims = listOf(claim))

    @Test
    fun unconfirmedReceiptsKeepTheClaimAfterOneRequest() = runBlocking {
        val record = startRecord()
        val receipts = listOf(
            MdmInstalled("other.app", 2, "2"),
            MdmInstalled("", 2, "2"),
            MdmInstalled(claim.packageName, 3, "3"),
            MdmInstalled(claim.packageName, 1, "1"),
            MdmInstalled(claim.packageName, 0, "0"),
            MdmInstalled(claim.packageName, -1, "-1"),
            MdmInstalled(claim.packageName, 0x1_0000_0002L, "higher"),
        )
        val original = stateFile.readText()

        for (receipt in receipts) {
            var requests = 0
            val result = installOutsideFile(claim.packageName, PackageVersion("1", 1), { error("install is pending") }) {
                requests++
                record.settleOutsideInstall(claim, receipt)
            }

            assertTrue("Expected a pending result for $receipt, got $result", result is OutsideFileInstallResult.Pending)
            assertEquals(1, requests)
            assertEquals(saved, record.state)
            assertEquals(original, stateFile.readText())
        }
    }

    @Test
    fun theExactReceiptRecordsTheInstallAndSettlesTheClaim() = runBlocking {
        val record = startRecord()

        val result = installOutsideFile(claim.packageName, null, { emptyList() }) {
            record.settleOutsideInstall(claim, MdmInstalled(claim.packageName, claim.versionCode.toLong(), "release"))
        }

        val settled = saved.copy(managedApps = listOf(claim.packageName), installClaims = emptyList())
        assertEquals(OutsideFileInstallResult.Installed(restartDevice = false), result)
        assertEquals(settled, record.state)
        assertEquals(settled, AppStateCodec.decode(stateFile.readText()))
    }

    @Test
    fun aMissingReplyReturnsPendingAfterOneRequest() = runBlocking {
        val timeout = RpcException(ErrorCode.TIMEOUT, "no reply")
        var requests = 0

        val result = installOutsideFile("example.app", PackageVersion("1", 1), { error("install is pending") }) {
            requests++
            throw timeout
        }

        assertEquals(OutsideFileInstallResult.Pending(timeout), result)
        assertEquals(1, requests)
    }

    @Test
    fun aDefiniteFailureRemainsAnInstallError() {
        val unavailable = RpcException(ErrorCode.UNAVAILABLE, "no connection")

        val failure = assertThrows(RpcException::class.java) {
            runBlocking {
                installOutsideFile("example.app", null, { emptyList() }) { throw unavailable }
            }
        }

        assertSame(unavailable, failure)
    }

    @Test
    fun aLocalRecordFailurePreservesTheConfirmedInstallAndRestartAdvisory() = runBlocking {
        val failure = OutsideInstallRecordException(IllegalStateException("record could not be saved"))

        val result = installOutsideFile("example.app", PackageVersion("1", 1), { listOf("example.app") }) {
            throw failure
        }

        assertEquals(OutsideFileInstallResult.Installed(restartDevice = true, recordWarning = failure.message), result)
    }

    private suspend fun CoroutineScope.startRecord(): PrimaryState {
        val store = AppStateStore(stateFile)
        store.loadOrSeed(saved)
        var published = AppState()
        val record = PrimaryState(store, this, { published }, { next, _ -> published = next }) { error(it) }
        record.start {}
        assertNull(record.awaitLoad())
        return record
    }
}
