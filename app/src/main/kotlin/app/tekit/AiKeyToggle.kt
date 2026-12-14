package app.tekit

import android.content.Context
import android.os.RemoteException
import android.util.Log
import android.widget.Toast
import app.tekit.bridge.IDaemonCallback
import app.tekit.bridge.IDaemonService
import app.tekit.protocol.Frame
import app.tekit.protocol.FrameCodec
import app.tekit.protocol.InputKeyFrames
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The AI key as a two-action switch for the assistant.
 *
 * Holding the key for at least [DISABLE_AFTER_MS] but less than [ENABLE_AFTER_MS] clears
 * `Settings.Secure.assistant` through the daemon's policy, so long-pressing Home no longer opens the
 * dock. Holding it for [ENABLE_AFTER_MS] or longer writes the setting back. A shorter press is
 * ignored, so the key keeps its vendor behaviour.
 *
 * The hold is measured by tekit-daemon: the key's input node belongs to `system`, and an
 * accessibility service on this ROM never receives the event. [onDaemonReady] is driven by the App's
 * session handshake rather than by the bridge attach, because the daemon only accepts a
 * subscription once it has published the session it authenticates against.
 */
internal object AiKeyToggle {
    /** Below this a press is the vendor's own use of the key. */
    const val DISABLE_AFTER_MS = 2_000L

    /** At or above this the hold enables the assistant again. */
    const val ENABLE_AFTER_MS = 60_000L

    /** What one completed hold asks for. */
    enum class Action { NONE, DISABLE, ENABLE }

    /** Classifies a hold of [heldMs]; a press under [DISABLE_AFTER_MS] is the key's vendor use. */
    fun action(heldMs: Long): Action = when {
        heldMs < DISABLE_AFTER_MS -> Action.NONE
        heldMs < ENABLE_AFTER_MS -> Action.DISABLE
        else -> Action.ENABLE
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** The App context, set once by [start] so a pushed hold can show its toast. */
    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var subscribed: IDaemonCallback? = null

    /** Set by the daemon's acknowledgement; a subscription without it never reached the device. */
    @Volatile
    private var armed = false

    private var toggling = false

    /** Set by the App so a stale daemon can be restarted instead of silently ignoring the key. */
    @Volatile
    var onStaleDaemon: (() -> Unit)? = null

    /** Set by the App so a successful subscription clears its restart guard. */
    @Volatile
    var onArmed: (() -> Unit)? = null

    /** Remembers the App context; the subscription itself follows the daemon handshake. */
    fun start(context: Context) {
        appContext = context.applicationContext
    }

    /**
     * Subscribes once the App has a live daemon session.
     *
     * A daemon that predates the subscription answers nothing at all: a transaction it does not know
     * is dropped, not refused, so `startKeyEvents` returning is no evidence of success. The armed
     * frame is, and its absence within [ARM_FAILURE] means the daemon is stale — that is reported
     * through [onStaleDaemon] so the App can restart it instead of leaving the key dead.
     */
    fun onDaemonReady(daemon: IDaemonService) {
        if (subscribed != null) return
        val callback = object : IDaemonCallback.Stub() {
            @Volatile
            var answered = false

            override fun onFrame(frame: String?) {
                if (frame == null) return
                answered = true
                when (val decoded = try {
                    FrameCodec.decode(frame)
                } catch (failure: RpcException) {
                    Log.w(TAG, "ignored an unreadable key frame: ${failure.describe()}")
                    return
                }) {
                    is Frame.Failure -> {
                        Log.w(
                            TAG,
                            "the daemon cannot report the AI key: ${decoded.error.message}",
                        )
                        subscribed = null
                    }
                    is Frame.Response -> deliver(frame)
                }
            }
        }
        try {
            daemon.startKeyEvents(callback)
            subscribed = callback
        } catch (failure: RemoteException) {
            Log.w(TAG, "the daemon died before the AI key subscription: ${failure.describe()}")
            return
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not subscribe to the AI key: ${failure.describe()}", failure)
            return
        }
        scope.launch {
            delay(ARM_FAILURE_MS)
            if (!callback.answered && !armed) {
                Log.w(TAG, "the daemon did not answer the AI key subscription; it is stale")
                subscribed = null
                onStaleDaemon?.invoke()
            }
        }
    }

    /** The daemon went away; the next handshake subscribes again. */
    fun onDaemonGone() {
        subscribed = null
        armed = false
    }

    private fun deliver(frame: String) {
        val context = appContext ?: return
        val event = try {
            InputKeyFrames.decode(frame)
        } catch (failure: RpcException) {
            Log.w(TAG, "ignored a malformed key frame: ${failure.describe()}")
            return
        }
        if (event.armed) {
            Log.i(TAG, "the AI key subscription is live")
            armed = true
            onArmed?.invoke()
            return
        }
        val heldMs = event.heldMs ?: return
        onHold(context, heldMs)
    }

    /**
     * Applies one hold the daemon measured. The frame arrives on a binder thread, which has no
     * looper, so the whole action runs on the main scope.
     *
     * A hold that arrives while a write is still running is dropped rather than queued: the next
     * hold re-states the intent anyway, and two writes racing would let an older one land last.
     */
    fun onHold(context: Context, heldMs: Long) {
        val action = action(heldMs)
        Log.i(TAG, "the AI key was held ${heldMs}ms: $action")
        if (action == Action.NONE) return
        scope.launch { apply(context, enabled = action == Action.ENABLE) }
    }

    private suspend fun apply(context: Context, enabled: Boolean) {
        if (toggling) return
        val application = context.applicationContext as? TekitApplication ?: return
        if (!DaemonRegistry.isConnected()) {
            toast(context, null)
            return
        }
        toggling = true
        try {
            withContext(Dispatchers.IO) {
                application.runtime.updateConfig { it.copy(assistantEnabled = enabled) }
            }
            if (application.runtime.state.config.aiKeyToast) {
                toast(context, enabled)
            }
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not turn the assistant ${if (enabled) "on" else "off"}", failure)
            toast(context, null)
        } finally {
            toggling = false
        }
    }

    private fun toast(context: Context, enabled: Boolean?) {
        val message = when (enabled) {
            true -> context.getString(R.string.ai_key_enabled)
            false -> context.getString(R.string.ai_key_disabled)
            null -> context.getString(R.string.ai_key_failed)
        }
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

    private const val TAG = "AiKeyToggle"

    /** How long a subscription may stay unanswered before the daemon is treated as stale. */
    private const val ARM_FAILURE_MS = 3_000L
}
