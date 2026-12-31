package app.tekit.install

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PackageOperationsTest {
    @Test
    fun suspensionIsRefusedWhileAPackageMutationHoldsTheLock() = runBlocking {
        val finishMutation = CompletableDeferred<Unit>()
        val mutation = launch(start = CoroutineStart.UNDISPATCHED) {
            PackageOperations.withLock { finishMutation.await() }
        }

        assertFalse(PackageOperations.tryWithLock { error("suspension ran during the mutation") })

        finishMutation.complete(Unit)
        mutation.join()
        assertTrue(PackageOperations.tryWithLock {})
    }

    @Test
    fun queuedPackageWorkWaitsForSuspensionToReleaseTheLock() = runBlocking {
        val finishSuspension = CompletableDeferred<Unit>()
        val suspension = launch(start = CoroutineStart.UNDISPATCHED) {
            assertTrue(PackageOperations.tryWithLock { finishSuspension.await() })
        }
        var mutationStarted = false

        val mutation = launch(start = CoroutineStart.UNDISPATCHED) {
            PackageOperations.withLock { mutationStarted = true }
        }
        assertFalse(mutationStarted)

        finishSuspension.complete(Unit)
        suspension.join()
        mutation.join()
        assertTrue(mutationStarted)
    }
}
