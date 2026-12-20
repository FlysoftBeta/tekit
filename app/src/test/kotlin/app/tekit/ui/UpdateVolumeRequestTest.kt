package app.tekit.ui

import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateVolumeRequestTest {
    private val directory = File("updates")
    private val volume = File(directory, "tekit.tar.zst.01")

    @Test
    fun selectionSurvivesALaterDismissal() = runBlocking {
        val request = UpdateVolumeRequest(2, directory, Job())
        request.select(volume)
        request.dismiss()

        assertEquals(volume, withTimeout(1_000) { request.awaitFile() })
    }

    @Test
    fun oldPickerCallbacksCannotAnswerTheSameVolumeNumberInANewUpdate() = runBlocking {
        val previous = UpdateVolumeRequest(2, directory, Job())
        val latePick = previous::select
        val lateDismiss = previous::dismiss
        previous.dismiss()

        val newDirectory = File("retry")
        val newVolume = File(newDirectory, volume.name)
        val current = UpdateVolumeRequest(2, newDirectory, Job())
        latePick(volume)
        lateDismiss()
        current.select(newVolume)

        assertNull(withTimeout(1_000) { previous.awaitFile() })
        assertEquals(newVolume, withTimeout(1_000) { current.awaitFile() })
    }

    @Test
    fun cancellingTheUpdateReleasesAnIndependentWaiter() = runBlocking {
        val update = Job()
        val request = UpdateVolumeRequest(2, directory, update)
        val waiter = async(start = CoroutineStart.UNDISPATCHED) { runCatching { request.awaitFile() } }
        try {
            withTimeout(1_000) {
                update.cancelAndJoin()
                assertTrue(waiter.await().exceptionOrNull() is CancellationException)
            }
        } finally {
            waiter.cancel()
        }
    }
}
