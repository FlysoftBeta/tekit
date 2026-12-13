package app.tekit.activation

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.os.Looper
import android.os.SystemClock
import android.view.InputEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.lang.reflect.Method

/**
 * Shell-bootstrap [WindowSource] over the system `UiAutomation`, which is not public SDK: the
 * instance, its connection and its service info are reached by reflection.
 *
 * Everything must run on one thread: `connect`, node reads, taps and [close] (UiAutomation binds
 * its accessibility connection to the calling thread). In `app_process` call
 * `Looper.prepareMainLooper()` before [connect] and drive the whole activation from a single
 * thread, closing in `finally`.
 */
class UiAutomationSource private constructor(
    private val automation: Any,
) : WindowSource, AutoCloseable {
    private val automationClass = automation.javaClass
    private val getRootInActiveWindow = method("getRootInActiveWindow")
    private val performGlobalAction = method("performGlobalAction", Int::class.javaPrimitiveType!!)
    private val injectInputEvent =
        method("injectInputEvent", InputEvent::class.java, Boolean::class.javaPrimitiveType!!)
    private val disconnect = method("disconnect")

    override fun window(): UiNode? {
        val root = getRootInActiveWindow.invoke(automation) as? AccessibilityNodeInfo ?: return null
        return AccessibilityNode(root)
    }

    override fun pressHome(): Boolean =
        performGlobalAction.invoke(automation, AccessibilityService.GLOBAL_ACTION_HOME) as Boolean

    override fun tap(x: Int, y: Int): Boolean {
        val downTime = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(
            downTime,
            downTime,
            MotionEvent.ACTION_DOWN,
            x.toFloat(),
            y.toFloat(),
            0,
        )
        val up = MotionEvent.obtain(
            downTime,
            downTime + TAP_INTERVAL_MILLIS,
            MotionEvent.ACTION_UP,
            x.toFloat(),
            y.toFloat(),
            0,
        )
        return try {
            inject(down) && inject(up)
        } catch (_: ReflectiveOperationException) {
            false
        } finally {
            down.recycle()
            up.recycle()
        }
    }

    override fun close() {
        disconnect.invoke(automation)
    }

    private fun inject(event: InputEvent): Boolean =
        injectInputEvent.invoke(automation, event, true) as Boolean

    private fun method(name: String, vararg parameterTypes: Class<*>): Method =
        try {
            automationClass.getMethod(name, *parameterTypes)
        } catch (missing: NoSuchMethodException) {
            throw IllegalStateException(
                "android.app.UiAutomation.$name is unavailable on this device",
                missing,
            )
        }

    companion object {
        /**
         * Creates and connects the automation and enables `FLAG_REPORT_VIEW_IDS`.
         *
         * @throws IllegalStateException when the connection fails or view ids cannot be enabled;
         * without them every [UiNode.viewId] is null and the engineering-mode UI is unlocatable.
         */
        fun connect(): UiAutomationSource {
            if (Looper.getMainLooper() == null) {
                throw IllegalStateException(
                    "Looper.prepareMainLooper() must run before UiAutomationSource.connect()",
                )
            }
            val automation = try {
                createAutomation()
            } catch (failure: ReflectiveOperationException) {
                throw IllegalStateException("cannot create android.app.UiAutomation", failure)
            }
            try {
                automation.javaClass.getMethod("connect").invoke(automation)
                enableReportViewIds(automation)
                return UiAutomationSource(automation)
            } catch (failure: Throwable) {
                disconnectAfterFailure(automation, failure)
                throw when (failure) {
                    is IllegalStateException -> failure
                    else -> IllegalStateException("cannot start UiAutomation", failure)
                }
            }
        }

        private fun createAutomation(): Any {
            val automationType = Class.forName("android.app.UiAutomation")
            val connection = Class.forName("android.app.UiAutomationConnection")
                .getDeclaredConstructor()
                .apply { isAccessible = true }
                .newInstance()
            val connectionType = Class.forName("android.app.IUiAutomationConnection")
            val constructor = try {
                automationType.getDeclaredConstructor(Looper::class.java, connectionType)
            } catch (_: NoSuchMethodException) {
                automationType.getDeclaredConstructor(
                    Looper::class.java,
                    connectionType,
                    Int::class.javaPrimitiveType!!,
                )
            }.apply { isAccessible = true }
            return if (constructor.parameterCount == 3) {
                constructor.newInstance(Looper.getMainLooper(), connection, 0)
            } else {
                constructor.newInstance(Looper.getMainLooper(), connection)
            }
        }

        private fun enableReportViewIds(automation: Any) {
            val getServiceInfo = try {
                automation.javaClass.getMethod("getServiceInfo")
            } catch (missing: NoSuchMethodException) {
                throw IllegalStateException(
                    "UiAutomation.getServiceInfo() is unavailable; FLAG_REPORT_VIEW_IDS cannot be enabled",
                    missing,
                )
            }
            val info = readServiceInfo(getServiceInfo, automation)
                ?: throw IllegalStateException(
                    "UiAutomation returned no AccessibilityServiceInfo; FLAG_REPORT_VIEW_IDS cannot be enabled",
                )
            info.flags = info.flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
            try {
                automation.javaClass
                    .getMethod("setServiceInfo", AccessibilityServiceInfo::class.java)
                    .invoke(automation, info)
            } catch (failure: ReflectiveOperationException) {
                throw IllegalStateException("cannot apply FLAG_REPORT_VIEW_IDS", failure)
            }
            val applied = readServiceInfo(getServiceInfo, automation)
            if (applied == null ||
                applied.flags and AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS == 0
            ) {
                throw IllegalStateException(
                    "UiAutomation did not enable FLAG_REPORT_VIEW_IDS; engineering-mode view ids are unavailable",
                )
            }
        }

        private fun readServiceInfo(getServiceInfo: Method, automation: Any): AccessibilityServiceInfo? =
            try {
                getServiceInfo.invoke(automation) as? AccessibilityServiceInfo
            } catch (failure: ReflectiveOperationException) {
                throw IllegalStateException("cannot read the UiAutomation service info", failure)
            }

        private fun disconnectAfterFailure(automation: Any, failure: Throwable) {
            try {
                automation.javaClass.getMethod("disconnect").invoke(automation)
            } catch (suppressed: Throwable) {
                failure.addSuppressed(suppressed)
            }
        }

        private const val TAP_INTERVAL_MILLIS = 40L
    }
}
