package app.tekit.dock

import android.graphics.Rect
import android.graphics.Region
import android.util.Log
import android.view.View
import android.view.ViewTreeObserver
import app.tekit.protocol.FloatingBounds
import java.lang.reflect.Proxy

/** Supplies window-local input bounds during ViewRootImpl's normal insets traversal. */
internal class PieTouchableRegion private constructor(private val view: View, private val api: Api) {
    val localBounds = Rect()
    private val listener = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(api.listener)) { proxy, method, args ->
        when (method.name) {
            "onComputeInternalInsets" -> {
                val info = args?.firstOrNull()
                if (info != null) {
                    (api.region.get(info) as Region).set(localBounds)
                    api.setMode.invoke(info, api.regionMode)
                }
                null
            }
            "equals" -> proxy === args?.firstOrNull()
            "hashCode" -> System.identityHashCode(proxy)
            "toString" -> "Floating window touch region"
            else -> null
        }
    }

    fun update(left: Int, top: Int, right: Int, bottom: Int) {
        if (localBounds.left == left && localBounds.top == top &&
            localBounds.right == right && localBounds.bottom == bottom) return
        localBounds.set(left, top, right, bottom)
        view.requestLayout()
    }

    fun close() {
        val observer = view.viewTreeObserver
        if (observer.isAlive) api.remove.invoke(observer, listener)
    }

    private class Api {
        val listener: Class<*> = Class.forName("android.view.ViewTreeObserver\$OnComputeInternalInsetsListener")
        private val info = Class.forName("android.view.ViewTreeObserver\$InternalInsetsInfo")
        val add = ViewTreeObserver::class.java.getMethod("addOnComputeInternalInsetsListener", listener)
        val remove = ViewTreeObserver::class.java.getMethod("removeOnComputeInternalInsetsListener", listener)
        val region = info.getField("touchableRegion")
        val setMode = info.getMethod("setTouchableInsets", Int::class.javaPrimitiveType)
        val regionMode = info.getField("TOUCHABLE_INSETS_REGION").getInt(null)
    }

    companion object {
        private val api by lazy {
            runCatching { Api() }.onFailure { Log.w("TekitFloatingWindows", "Window touch regions are unavailable", it) }
                .getOrNull()
        }

        fun attach(view: View, bounds: FloatingBounds): PieTouchableRegion? {
            val methods = api ?: return null
            return try {
                PieTouchableRegion(view, methods).also {
                    it.localBounds.set(0, 0, bounds.width, bounds.height)
                    methods.add.invoke(view.viewTreeObserver, it.listener)
                }
            } catch (failure: Exception) {
                Log.w("TekitFloatingWindows", "Could not attach the window touch region", failure)
                null
            }
        }
    }
}
