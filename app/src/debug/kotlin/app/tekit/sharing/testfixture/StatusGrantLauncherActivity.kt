package app.tekit.sharing.testfixture

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import java.util.concurrent.CompletableFuture

/** Starts the test APK from the URI grant owner's foreground activity. */
@Suppress("DEPRECATION")
class StatusGrantLauncherActivity : Activity() {
    private var pendingResult: CompletableFuture<Bundle>? = null

    fun launchProbe(intent: Intent, result: CompletableFuture<Bundle>) {
        check(pendingResult == null)
        pendingResult = result
        try {
            startActivityForResult(intent, PROBE_REQUEST)
        } catch (failure: RuntimeException) {
            pendingResult = null
            result.completeExceptionally(failure)
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != PROBE_REQUEST) return

        val result = pendingResult ?: return
        pendingResult = null
        val payload = data?.extras
        if (resultCode == RESULT_OK && payload != null) {
            result.complete(payload)
        } else {
            result.completeExceptionally(IllegalStateException("Status probe returned result code $resultCode without data"))
        }
    }

    private companion object {
        const val PROBE_REQUEST = 1
    }
}
