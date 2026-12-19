package app.tekit

import app.tekit.primary.CompanionSetupTrigger
import app.tekit.protocol.CompanionSetupFailure
import app.tekit.protocol.CompanionSetupResult
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcError
import app.tekit.state.AppState
import app.tekit.state.AppStateStore
import app.tekit.state.CompanionSetupIntent
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CompanionSetupTriggerTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun `a pending intent requests the setup`() {
        assertTrue(
            CompanionSetupTrigger.shouldRequest(
                intent = CompanionSetupIntent.PENDING,
                alreadyRequested = false,
            ),
        )
    }

    @Test
    fun `done and manual-only intents do not request the setup`() {
        for (intent in listOf(CompanionSetupIntent.DONE, CompanionSetupIntent.MANUAL_ONLY)) {
            assertFalse(
                intent.name,
                CompanionSetupTrigger.shouldRequest(
                    intent = intent,
                    alreadyRequested = false,
                ),
            )
        }
    }

    @Test
    fun `the request is made once per process`() {
        assertFalse(
            CompanionSetupTrigger.shouldRequest(
                intent = CompanionSetupIntent.PENDING,
                alreadyRequested = true,
            ),
        )
    }

    @Test
    fun `a fresh install is seeded pending before a later write`() {
        val file = File(temp.root, "app-state.json")
        val store = AppStateStore(file)
        assertFalse(file.exists())

        val seeded = CompanionSetupTrigger.loadOrSeedFreshInstall(store)

        assertEquals(CompanionSetupIntent.PENDING, seeded.companionSetupIntent)
        assertTrue(file.exists())
        assertEquals(
            CompanionSetupIntent.PENDING,
            AppStateStore(file).load().companionSetupIntent,
        )
        val configured = store.update { it.copy(config = it.config.copy(usbDebugging = true)) }
        assertEquals(CompanionSetupIntent.PENDING, configured.companionSetupIntent)
        assertTrue(configured.config.usbDebugging)
    }

    @Test
    fun `an existing record is not seeded again`() {
        val file = File(temp.root, "app-state.json")
        val store = AppStateStore(file)
        store.save(AppState(companionSetupIntent = CompanionSetupIntent.MANUAL_ONLY))

        val seeded = CompanionSetupTrigger.loadOrSeedFreshInstall(store)

        assertEquals(CompanionSetupIntent.MANUAL_ONLY, seeded.companionSetupIntent)
        assertEquals(
            CompanionSetupIntent.MANUAL_ONLY,
            AppStateStore(file).load().companionSetupIntent,
        )
    }

    @Test
    fun `an unreadable record cannot supply a fresh install policy`() {
        val file = File(temp.root, "app-state.json")
        val corrupt = "{"
        file.writeText(corrupt)
        val store = AppStateStore(file)

        assertThrows(IllegalStateException::class.java) { CompanionSetupTrigger.loadOrSeedFreshInstall(store) }
        assertEquals(corrupt, file.readText())
        assertThrows(IllegalStateException::class.java) {
            store.update(requireValid = true) { AppState(companionSetupIntent = CompanionSetupIntent.PENDING) }
        }
        assertEquals(corrupt, file.readText())
    }

    @Test
    fun `a successful result records done`() {
        assertEquals(
            CompanionSetupIntent.DONE,
            CompanionSetupTrigger.afterResult(
                CompanionSetupIntent.PENDING,
                CompanionSetupResult(emptyList()),
            ),
        )
    }

    @Test
    fun `a failed or uncertain result keeps pending`() {
        val failed =
            CompanionSetupResult(
                listOf(CompanionSetupFailure(RpcError(ErrorCode.INTERNAL, "row write failed"))),
            )

        assertEquals(
            CompanionSetupIntent.PENDING,
            CompanionSetupTrigger.afterResult(CompanionSetupIntent.PENDING, failed),
        )
        assertEquals(
            CompanionSetupIntent.PENDING,
            CompanionSetupTrigger.afterResult(CompanionSetupIntent.PENDING, null),
        )
    }

    @Test
    fun `a setup result preserves manual-only setup`() {
        assertEquals(
            CompanionSetupIntent.MANUAL_ONLY,
            CompanionSetupTrigger.afterResult(
                CompanionSetupIntent.MANUAL_ONLY,
                CompanionSetupResult(emptyList()),
            ),
        )
        assertEquals(
            CompanionSetupIntent.MANUAL_ONLY,
            CompanionSetupTrigger.afterResult(CompanionSetupIntent.MANUAL_ONLY, null),
        )
    }

    @Test
    fun `a retry records pending and requests the setup again`() {
        val retried =
            CompanionSetupTrigger.retry(
                AppState(companionSetupIntent = CompanionSetupIntent.MANUAL_ONLY),
            )

        assertEquals(CompanionSetupIntent.PENDING, retried.companionSetupIntent)
        assertTrue(
            CompanionSetupTrigger.shouldRequest(
                intent = retried.companionSetupIntent,
                alreadyRequested = false,
            ),
        )
    }

    @Test
    fun `an explicit retry runs a handshake when the setup was not requested`() {
        assertTrue(CompanionSetupTrigger.retryNeedsHandshake(setupRequested = false))
    }

    @Test
    fun `an explicit retry skips the handshake after a handshake requested the setup`() {
        assertFalse(CompanionSetupTrigger.retryNeedsHandshake(setupRequested = true))
    }

    @Test
    fun `a successful result has no failure message`() {
        assertNull(CompanionSetupTrigger.resultMessage(CompanionSetupResult(emptyList())))
    }

    @Test
    fun `a failed result names every failed item`() {
        val result =
            CompanionSetupResult(
                listOf(
                    CompanionSetupFailure(RpcError(ErrorCode.INTERNAL, "row write failed")),
                    CompanionSetupFailure(RpcError(ErrorCode.UNAVAILABLE, "install failed")),
                ),
            )
        assertEquals(
            "主侧 Companion 设置未完成，2 项失败：" +
                "INTERNAL：row write failed；UNAVAILABLE：install failed",
            CompanionSetupTrigger.resultMessage(result),
        )
    }
}
