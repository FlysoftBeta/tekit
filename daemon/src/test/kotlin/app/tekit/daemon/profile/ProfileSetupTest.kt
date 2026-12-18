package app.tekit.daemon.profile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileSetupTest {
    private val mainUser = ProfileUser(
        userId = 0,
        managed = false,
        enabled = true,
        quietMode = false,
        initialized = true,
    )

    private fun managed(
        id: Int = 10,
        enabled: Boolean = true,
        quiet: Boolean = false,
    ) = ProfileUser(
        userId = id,
        managed = true,
        enabled = enabled,
        quietMode = quiet,
        initialized = true,
    )

    private class Marker(var value: String? = null) {
        val writes = mutableListOf<String>()

        fun write(next: String) {
            writes += next
            value = next
        }
    }

    private class Clock {
        var now = 0L
        val sleeps = mutableListOf<Long>()

        fun sleep(ms: Long) {
            sleeps += ms
            now += ms
        }
    }

    private class FakeDevices(
        var users: List<ProfileUser>,
        var createResult: Int? = null,
        var running: Boolean = false,
        var unlocked: Boolean = false,
        var initialized: Boolean = true,
    ) : ProfileSetupDevices {
        var createCalls = 0
        var startCalls = 0
        var lastDisallowed: List<String>? = null
        var onStart: (() -> Unit)? = null
        private var created: ProfileUser? = null

        override fun profiles(parentUserId: Int): List<ProfileUser> =
            if (created == null) users else users + created!!

        override fun createProfile(
            name: String,
            parentUserId: Int,
            disallowedPackages: Array<String>,
        ): Int? {
            createCalls++
            lastDisallowed = disallowedPackages.toList()
            created = createResult?.takeIf(ProfileSetupRules::isValidUserId)?.let { id ->
                ProfileUser(
                    userId = id,
                    managed = true,
                    enabled = true,
                    quietMode = false,
                    initialized = initialized,
                )
            }
            return createResult
        }

        override fun startUserInBackground(userId: Int): Boolean {
            startCalls++
            onStart?.invoke()
            return running
        }

        override fun isUserRunning(userId: Int): Boolean = running

        override fun isUserUnlocked(userId: Int): Boolean = unlocked
    }

    private fun setup(
        devices: FakeDevices,
        marker: Marker,
        clock: Clock,
        timeoutMs: Long = 1_000L,
        disallowed: List<String> = listOf("com.example.a"),
    ): ProfileSetup = ProfileSetup(
        devices = devices,
        readMarker = { marker.value },
        writeMarker = marker::write,
        disallowedPackages = { disallowed },
        now = { clock.now },
        sleep = clock::sleep,
        timeoutMs = timeoutMs,
    )

    private fun failureOf(block: () -> Unit): String = try {
        block()
        throw AssertionError("the setup should have failed")
    } catch (failure: ProfileSetupFailure) {
        failure.message ?: ""
    }

    @Test
    fun `create writes the marker before starting the new profile`() {
        val marker = Marker()
        val clock = Clock()
        var markerAtStart: String? = null
        val devices = FakeDevices(users = listOf(mainUser), createResult = 10)
        devices.onStart = {
            markerAtStart = marker.value
            devices.running = true
            devices.unlocked = true
        }

        assertEquals(10, setup(devices, marker, clock).run())

        assertEquals(listOf("10"), marker.writes)
        assertEquals("10", markerAtStart)
        assertEquals(1, devices.createCalls)
        assertEquals(1, devices.startCalls)
        assertEquals(listOf("com.example.a"), devices.lastDisallowed)
        assertTrue(clock.sleeps.isEmpty())
    }

    @Test
    fun `create disallows the App package policy applied to the main user package facts`() {
        val marker = Marker()
        val devices = FakeDevices(users = listOf(mainUser), createResult = 10)
        devices.onStart = {
            devices.running = true
            devices.unlocked = true
        }
        val facts = listOf(
            ProfilePackageFact("android", SystemPackageFilter.FLAG_SYSTEM),
            ProfilePackageFact("com.android.settings", SystemPackageFilter.FLAG_SYSTEM),
            ProfilePackageFact("com.example.system", SystemPackageFilter.FLAG_SYSTEM),
            ProfilePackageFact("app.tekit", 0),
        )

        assertEquals(
            10,
            setup(
                devices = devices,
                marker = marker,
                clock = Clock(),
                disallowed = ProfileSetupPackages.disallowedPackages(facts),
            ).run(),
        )

        assertEquals(listOf("com.example.system"), devices.lastDisallowed)
    }

    @Test
    fun `create keeps the marker when the profile cannot be started`() {
        val marker = Marker()
        val devices = FakeDevices(users = listOf(mainUser), createResult = 10)

        val message = failureOf { setup(devices, marker, Clock()).run() }

        assertTrue(message.contains("did not start"))
        assertEquals("10", marker.value)
        assertEquals(listOf("10"), marker.writes)
        assertEquals(1, devices.startCalls)
    }

    @Test
    fun `create keeps the marker when the started profile never unlocks`() {
        val marker = Marker()
        val clock = Clock()
        val devices = FakeDevices(users = listOf(mainUser), createResult = 10)
        devices.onStart = { devices.running = true }

        val message = failureOf { setup(devices, marker, clock).run() }

        assertTrue(message.contains("did not become ready"))
        assertTrue(message.contains("unlocked=false"))
        assertEquals("10", marker.value)
        assertEquals(listOf("10"), marker.writes)
        assertEquals(1, devices.startCalls)
    }

    @Test
    fun `create waits for the initialized flag before reporting ready`() {
        val marker = Marker()
        val clock = Clock()
        val devices = FakeDevices(
            users = listOf(mainUser),
            createResult = 10,
            initialized = false,
        )
        devices.onStart = {
            devices.running = true
            devices.unlocked = true
        }

        val message = failureOf { setup(devices, marker, clock).run() }

        assertTrue(message.contains("did not become ready"))
        assertTrue(message.contains("initialized=false"))
        assertEquals("10", marker.value)
    }

    @Test
    fun `create with a null or invalid user id writes no marker`() {
        for (created in listOf<Int?>(null, 0, -1, 100_000)) {
            val marker = Marker()
            val devices = FakeDevices(users = listOf(mainUser), createResult = created)

            failureOf { setup(devices, marker, Clock()).run() }

            assertTrue(marker.writes.isEmpty())
            assertEquals(1, devices.createCalls)
            assertEquals(0, devices.startCalls)
        }
    }

    @Test
    fun `adopt does not recreate or rewrite the marker of a ready profile`() {
        val marker = Marker("10")
        val devices = FakeDevices(
            users = listOf(mainUser, managed(id = 10)),
            running = true,
            unlocked = true,
        )

        assertEquals(10, setup(devices, marker, Clock()).run())

        assertEquals(0, devices.createCalls)
        assertEquals(0, devices.startCalls)
        assertTrue(marker.writes.isEmpty())
    }

    @Test
    fun `adopt starts a not-running profile and waits until it is ready`() {
        val marker = Marker("10")
        val devices = FakeDevices(
            users = listOf(mainUser, managed(id = 10)),
            running = false,
            unlocked = false,
        )
        devices.onStart = {
            devices.running = true
            devices.unlocked = true
        }

        assertEquals(10, setup(devices, marker, Clock()).run())

        assertEquals(0, devices.createCalls)
        assertEquals(1, devices.startCalls)
        assertTrue(marker.writes.isEmpty())
    }

    @Test
    fun `adopt times out without recreating or rewriting the marker`() {
        val marker = Marker("10")
        val clock = Clock()
        val devices = FakeDevices(
            users = listOf(mainUser, managed(id = 10)),
            running = true,
            unlocked = false,
        )

        val message = failureOf { setup(devices, marker, clock).run() }

        assertTrue(message.contains("did not become ready"))
        assertTrue(message.contains("unlocked=false"))
        assertEquals(listOf(500L, 500L), clock.sleeps)
        assertEquals("10", marker.value)
        assertTrue(marker.writes.isEmpty())
        assertEquals(0, devices.createCalls)
        assertEquals(0, devices.startCalls)
    }

    @Test
    fun `a managed profile without a marker conflicts before creating or starting`() {
        val marker = Marker()
        val devices = FakeDevices(
            users = listOf(mainUser, managed(id = 10)),
            running = true,
            unlocked = true,
        )

        val message = failureOf { setup(devices, marker, Clock()).run() }

        assertTrue(message.contains(ProfileSetupRules.CONFLICT_EXISTING_WITHOUT_MARKER))
        assertEquals(0, devices.createCalls)
        assertEquals(0, devices.startCalls)
        assertTrue(marker.writes.isEmpty())
    }
}
