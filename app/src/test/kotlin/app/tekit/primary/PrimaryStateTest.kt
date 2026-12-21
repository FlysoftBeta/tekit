package app.tekit.primary

import app.tekit.state.AppConfig
import app.tekit.state.AppState
import app.tekit.state.AppStateCodec
import app.tekit.state.AppStateStore
import app.tekit.state.CompanionSetupIntent
import app.tekit.state.InstallerAppConfig
import app.tekit.state.LogCollectConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PrimaryStateTest {
    @get:Rule val temp = TemporaryFolder()

    private val stateFile get() = temp.root.resolve(AppStateStore.FILE_NAME)

    @Test(timeout = 5_000)
    fun startupPreservesSavedStateMatchingFreshDefaultsAndIgnoresInstallerConfig() {
        assertExistingRecordPreserved(
            AppState(companionSetupIntent = CompanionSetupIntent.PENDING),
            installCompanion = false,
        )
    }

    @Test(timeout = 5_000)
    fun reinstallPreservesUserPreferencesAndManualSetup() {
        assertExistingRecordPreserved(
            AppState(
                config = AppConfig(autoActivation = false),
                vpnWanted = false,
                companionSetupIntent = CompanionSetupIntent.MANUAL_ONLY,
            ),
            installCompanion = true,
        )
    }

    private fun assertExistingRecordPreserved(saved: AppState, installCompanion: Boolean) {
        runBlocking {
            val json = Json.parseToJsonElement(AppStateCodec.encode(saved)).jsonObject
            val original = JsonObject(json - "installerConfigPending").toString() + "\n"
            stateFile.writeText(original)
            val published = MutableStateFlow(AppState())
            lateinit var record: PrimaryState
            record = PrimaryState(
                store = AppStateStore(stateFile),
                scope = this,
                readPublished = { published.value },
                publish = { next, _ ->
                    assertFalse(record.loaded)
                    published.value = next
                },
                reportError = { error(it) },
            )

            val ready = CompletableDeferred<Unit>()
            record.startWhenConfigured(published) {
                assertTrue(record.loaded)
                assertEquals(saved, record.state)
                ready.complete(Unit)
            }
            record.start { error("started again while loading") }
            assertNull(record.awaitLoad())
            ready.await()
            record.start { error("started again after loading") }

            assertTrue(record.loaded)
            assertEquals(saved, record.state)
            assertFalse(record.settleInstallerConfig(installCompanion) {
                error("decoded installer config for a settled record")
            })
            assertEquals(original, stateFile.readText())
        }
    }

    @Test(timeout = 5_000)
    fun startupReportsMalformedJsonWithoutPublishingOrApplyingInstallerConfig() {
        assertStartupFailed("""{"managedApps":["private.fixture.app"],"config":""")
    }

    @Test(timeout = 5_000)
    fun startupRequiresAnExplicitSavedVpnSwitch() {
        assertStartupFailed("""{"version":3,"config":{"autoActivation":false}}""")
    }

    @Test(timeout = 5_000)
    fun startupRequiresAnExplicitSavedAutoActivationSwitch() {
        assertStartupFailed("""{"version":3,"config":{},"vpnWanted":false}""")
    }

    private fun assertStartupFailed(original: String) = runBlocking {
        val file = stateFile
        file.writeText(original)
        val errors = mutableListOf<String>()
        val record = PrimaryState(
            store = AppStateStore(file),
            scope = this,
            readPublished = { AppState() },
            publish = { _, _ -> error("unreadable record was published") },
            reportError = { errors.add(it) },
        )

        record.start { error("unreadable state scheduled startup") }
        val failure = record.awaitLoad()

        assertFalse(record.loaded)
        assertEquals(failure, record.awaitSettingsLoad())
        assertFalse(record.settleInstallerConfig(installCompanion = false) {
            error("decoded installer config for an unreadable record")
        })
        assertEquals(errors.single(), failure)
        assertTrue(errors.single().contains("app-state.json"))
        assertFalse("The startup page must not include record contents", errors.single().contains("private.fixture.app"))
        assertEquals(original, file.readText())
    }

    @Test(timeout = 5_000)
    fun settingsShareLoadRetriesAndSettleInstallerConfigOnceAfterSeedRecovers() = runBlocking {
        val blockedWrite = temp.newFolder("${stateFile.name}.tmp")
        val blocker = blockedWrite.resolve("blocker").apply { writeText("occupied") }
        val published = MutableStateFlow(AppState())
        val publications = mutableListOf<AppState>()
        val errors = mutableListOf<String>()
        val clearedErrors = mutableListOf<String>()
        val configured = CompletableDeferred<AppState>()
        val record = PrimaryState(
            store = AppStateStore(stateFile),
            scope = this,
            readPublished = { published.value },
            publish = { next, _ ->
                assertEquals(next, AppStateCodec.decode(stateFile.readText()))
                publications.add(next)
                published.value = next
            },
            clearLoadError = { clearedErrors.add(it) },
            reportError = { errors.add(it) },
        )
        record.startWhenConfigured(published) { assertTrue(configured.complete(published.value)) }
        val first = async(start = CoroutineStart.UNDISPATCHED) { record.awaitSettingsLoad() }
        assertFalse(first.isCompleted)
        val failure = checkNotNull(first.await())
        assertTrue(failure.contains("cannot write app state"))
        assertEquals(listOf(failure), errors)
        assertFalse(stateFile.exists())

        val retry = async(start = CoroutineStart.UNDISPATCHED) { record.awaitSettingsLoad() }
        val concurrentRetry = async(start = CoroutineStart.UNDISPATCHED) { record.awaitSettingsLoad() }
        assertFalse(retry.isCompleted)
        assertFalse(concurrentRetry.isCompleted)
        assertEquals(failure, retry.await())
        assertEquals(failure, concurrentRetry.await())
        assertEquals(listOf(failure, failure), errors)
        assertFalse(record.loaded)
        assertFalse(configured.isCompleted)
        assertTrue(publications.isEmpty())
        assertTrue(clearedErrors.isEmpty())

        assertTrue(blocker.delete())
        assertTrue(blockedWrite.delete())
        assertEquals(failure, record.awaitLoad())
        record.start { error("started again after the seed failed") }
        val config = AppConfig(usbDebugging = true)
        var decoded = 0
        val settings = List(2) {
            async(start = CoroutineStart.UNDISPATCHED) {
                assertNull(record.awaitSettingsLoad())
                record.settleInstallerConfig(installCompanion = true) {
                    decoded++
                    config
                }
            }
        }
        assertTrue(settings.none { it.isCompleted })
        assertFalse(record.loaded)
        assertFalse(configured.isCompleted)
        assertEquals(1, settings.count { it.await() })
        assertEquals(1, decoded)
        assertEquals(listOf(failure), clearedErrors)
        val seeded = AppState(companionSetupIntent = CompanionSetupIntent.PENDING, installerConfigPending = true)
        val expected = seeded.copy(config = config, installerConfigPending = false)
        assertEquals(listOf(seeded, expected), publications)
        assertEquals(expected, configured.await())
        assertTrue(record.loaded)
        assertNull(record.awaitSettingsLoad())
    }

    @Test(timeout = 5_000)
    fun installerConfigSuspendsWhileLoadingAndACancelledRequestCannotSave() = runBlocking {
        val file = stateFile
        val store = AppStateStore(file)
        val published = MutableStateFlow(AppState())
        val changes = mutableListOf<PrimaryStateChanges>()
        val configured = CompletableDeferred<AppState>()
        val record = PrimaryState(
            store = store,
            scope = this,
            readPublished = { published.value },
            publish = { next, initial ->
                changes.add(primaryStateChanges(published.value, next, initial))
                published.value = next
            },
            reportError = { error(it) },
        )
        record.startWhenConfigured(published) { configured.complete(published.value) }
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) {
            record.settleInstallerConfig(installCompanion = false) { error("cancelled request reached config decoding") }
        }

        assertFalse(cancelled.isCompleted)
        assertFalse(record.loaded)
        cancelled.cancel()
        assertNull(record.awaitLoad())
        assertFalse(configured.isCompleted)
        val config = AppConfig(usbDebugging = true, logCollect = LogCollectConfig(enabled = true))
        val applied = record.settleInstallerConfig(installCompanion = true) {
            val initial = AppState(
                companionSetupIntent = CompanionSetupIntent.PENDING,
                installerConfigPending = true,
            )
            assertEquals(initial, record.state)
            assertEquals(initial, AppStateCodec.decode(file.readText()))
            config
        }

        assertTrue(applied)
        assertTrue(cancelled.isCancelled)
        assertEquals(listOf(PrimaryStateChanges(), PrimaryStateChanges()), changes)
        val expected = AppState(config = config, companionSetupIntent = CompanionSetupIntent.PENDING)
        assertEquals(expected, configured.await())
        assertEquals(expected, record.state)
        assertEquals(expected, AppStateCodec.decode(file.readText()))
    }

    @Test
    fun installerPreferencesCanApplyAfterPrimaryRestartsBeforeFirstSettings() = runBlocking {
        val first = startRecord()
        val seeded = first.state
        assertTrue(seeded.installerConfigPending)
        assertEquals(seeded, AppStateCodec.decode(stateFile.readText()))

        val restarted = startRecord()
        val config = AppConfig(usbDebugging = true)
        assertEquals(seeded, restarted.state)
        assertTrue(restarted.settleInstallerConfig(installCompanion = false) { config })
        val expected = seeded.copy(
            config = config,
            companionSetupIntent = CompanionSetupIntent.MANUAL_ONLY,
            installerConfigPending = false,
        )
        assertEquals(expected, restarted.state)
        assertSettledAfterRestart(expected)
    }

    @Test(timeout = 5_000)
    fun nonConfigSaveAndCancellationDuringPreparationLeaveInstallerConfigPending() = runBlocking {
        val first = startRecord()
        val saved = first.persist { it.copy(vpnWanted = false) }
        assertTrue(saved.installerConfigPending)
        val config = AppConfig(usbDebugging = true)
        val cancelled = async {
            first.settleInstallerConfig(installCompanion = false) {
                coroutineContext.cancel()
                config
            }
        }
        cancelled.join()
        assertTrue(cancelled.isCancelled)
        assertEquals(saved, first.state)
        assertEquals(saved, AppStateCodec.decode(stateFile.readText()))

        val configured = CompletableDeferred<AppState>()
        val restarted = startRecord(onConfigured = { configured.complete(it) })
        assertFalse(configured.isCompleted)
        assertTrue(restarted.settleInstallerConfig(installCompanion = true) { config })
        assertEquals(saved.copy(config = config, installerConfigPending = false), restarted.state)
        assertEquals(restarted.state, configured.await())
    }

    @Test
    fun publicationOfSavedConfigIdentifiesChangedSettings() = runBlocking {
        val file = stateFile
        val store = AppStateStore(file)
        val saved = AppConfig(usbDebugging = true, logCollect = LogCollectConfig(enabled = true))
        store.loadOrSeed(AppState(config = saved))
        var published = AppState()
        lateinit var changes: PrimaryStateChanges
        val record = PrimaryState(
            store = store,
            scope = this,
            readPublished = { published },
            publish = { next, initial ->
                assertEquals(next, AppStateCodec.decode(file.readText()))
                changes = primaryStateChanges(published, next, initial)
                published = next
            },
            reportError = { error(it) },
        )
        record.start {}
        assertNull(record.awaitLoad())
        assertEquals(PrimaryStateChanges(), changes)

        record.persist { it.copy(vpnWanted = false) }
        assertEquals(PrimaryStateChanges(), changes)
        record.persistConfig { it.copy() }
        assertEquals(PrimaryStateChanges(), changes)
        record.persistConfig {
            it.copy(
                findProcess = true,
                blockTelemetry = false,
                useLocalPolicy = false,
                localPolicy = it.localPolicy.copy(teaManage = false),
            )
        }
        assertEquals(PrimaryStateChanges(), changes)

        record.persistConfig { it.copy(usbDebugging = false) }
        assertEquals(PrimaryStateChanges(devicePolicy = true), changes)
        record.persistConfig { it.copy(logCollect = it.logCollect.copy(bootTrigger = true)) }
        assertEquals(PrimaryStateChanges(logCollection = true), changes)
        record.persistConfig { AppConfig() }
        assertEquals(PrimaryStateChanges(logCollection = true), changes)
        record.persistConfig { it.copy(autoActivation = false, logCollect = it.logCollect.copy(enabled = true)) }
        assertEquals(PrimaryStateChanges(devicePolicy = true, logCollection = true), changes)
    }

    @Test
    fun explicitConfigSaveSurvivesReinstall() = runBlocking {
        val first = startRecord()
        val edited = first.persistConfig { it.copy(allowBluetooth = true) }

        assertEquals(AppConfig(allowBluetooth = true), edited.config)
        assertSettledAfterRestart(edited)
    }

    @Test(timeout = 5_000)
    fun unchangedExplicitConfigSaveSettlesTheDefaultPreferences() = runBlocking {
        val configured = CompletableDeferred<AppState>()
        val first = startRecord(onConfigured = { configured.complete(it) })
        assertFalse(configured.isCompleted)
        val saved = first.persistConfig { it }

        assertEquals(AppConfig(), saved.config)
        assertEquals(saved, configured.await())
        assertSettledAfterRestart(saved)
    }

    @Test(timeout = 5_000)
    fun firstSettingsWithoutPayloadSettlesTheDefaultPreferences() = runBlocking {
        val configured = CompletableDeferred<AppState>()
        val first = startRecord(onConfigured = { configured.complete(it) })
        assertFalse(configured.isCompleted)

        assertFalse(first.settleInstallerConfig(installCompanion = true) { null })
        assertEquals(AppConfig(), first.state.config)
        assertEquals(CompanionSetupIntent.PENDING, first.state.companionSetupIntent)
        assertEquals(first.state, configured.await())
        assertSettledAfterRestart(first.state, installCompanion = false)
    }

    @Test
    fun firstSettingsCanSkipCompanionWithoutConfigPayload() = runBlocking {
        val first = startRecord()

        assertFalse(first.settleInstallerConfig(installCompanion = false) { null })
        assertEquals(AppConfig(), first.state.config)
        assertEquals(CompanionSetupIntent.MANUAL_ONLY, first.state.companionSetupIntent)
        assertFalse(first.state.companionInstalled)
        assertSettledAfterRestart(first.state)
    }

    @Test
    fun firstSettingsCanSkipCompanionWithIgnoredInvalidConfigPayload() = runBlocking {
        val first = startRecord()

        assertFalse(first.settleInstallerConfig(installCompanion = false) {
            assertThrows(IllegalArgumentException::class.java) { InstallerAppConfig.decode("invalid Base64!") }
            null
        })
        assertEquals(AppConfig(), first.state.config)
        assertEquals(CompanionSetupIntent.MANUAL_ONLY, first.state.companionSetupIntent)
        assertSettledAfterRestart(first.state)
    }

    @Test(timeout = 5_000)
    fun failedInstallerSaveLeavesTheRecordEligibleForOneSuccessfulRetryAfterRestart() = runBlocking {
        val file = stateFile
        val published = mutableListOf<AppState>()
        val config = AppConfig(usbDebugging = true, logCollect = LogCollectConfig(enabled = true))
        val initial = coroutineScope {
            val configured = CompletableDeferred<AppState>()
            val record = startRecord(onConfigured = { configured.complete(it) }) { published.add(it) }
            val seeded = published.single()
            val original = file.readText()

            // A directory at the sibling temp-file path prevents the actual store write.
            val blockedWrite = temp.newFolder("${file.name}.tmp")
            val blocker = blockedWrite.resolve("blocker").apply { writeText("occupied") }
            val failure = runCatching {
                record.settleInstallerConfig(installCompanion = false) { config }
            }.exceptionOrNull()
            assertTrue(failure is IllegalStateException && failure.message.orEmpty().contains("cannot write app state"))
            assertEquals(original, file.readText())
            assertEquals(listOf(seeded), published)
            assertFalse(configured.isCompleted)

            assertTrue(blocker.delete())
            assertTrue(blockedWrite.delete())
            coroutineContext.cancelChildren()
            seeded
        }
        val configured = CompletableDeferred<AppState>()
        val restarted = startRecord(onConfigured = { configured.complete(it) }) { published.add(it) }
        assertFalse(configured.isCompleted)
        assertTrue(restarted.settleInstallerConfig(installCompanion = false) { config })
        val expected = initial.copy(
            config = config,
            companionSetupIntent = CompanionSetupIntent.MANUAL_ONLY,
            installerConfigPending = false,
        )
        assertEquals(expected, configured.await())
        assertEquals(listOf(initial, initial, expected), published)
        assertEquals(expected, AppStateCodec.decode(file.readText()))
        assertSettledAfterRestart(expected)
    }

    private suspend fun CoroutineScope.assertSettledAfterRestart(expected: AppState, installCompanion: Boolean = true) {
        assertFalse(expected.installerConfigPending)
        val restarted = startRecord()
        assertEquals(expected, restarted.state)
        assertFalse(restarted.settleInstallerConfig(installCompanion) { error("decoded installer config after settlement") })
        assertEquals(expected, AppStateCodec.decode(stateFile.readText()))
    }

    private suspend fun CoroutineScope.startRecord(
        onConfigured: ((AppState) -> Unit)? = null,
        onPublish: (AppState) -> Unit = {},
    ): PrimaryState {
        val published = MutableStateFlow(AppState())
        val record = PrimaryState(
            store = AppStateStore(stateFile),
            scope = this,
            readPublished = { published.value },
            publish = { next, _ ->
                assertEquals(next, AppStateCodec.decode(stateFile.readText()))
                published.value = next
                onPublish(next)
            },
            reportError = { error(it) },
        )
        if (onConfigured == null) {
            record.start {}
        } else {
            record.startWhenConfigured(published) { onConfigured(published.value) }
        }
        assertNull(record.awaitLoad())
        return record
    }
}
