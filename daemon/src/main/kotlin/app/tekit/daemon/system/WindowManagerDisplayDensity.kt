package app.tekit.daemon.system

import android.os.RemoteException
import android.view.Display
import android.view.IWindowManager
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe

internal interface DisplayDensityAccess {
    fun readInitialDensity(): Int

    fun readBaseDensity(): Int

    fun setForcedDensity(density: Int)

    fun clearForcedDensity()
}

/** Uses a window manager binder supplied through an App attachment. */
internal class WindowManagerDisplayDensity(
    private val windowManager: () -> IWindowManager?,
    private val userId: Int,
) : DisplayDensityAccess {
    override fun readInitialDensity(): Int = call { getInitialDisplayDensity(Display.DEFAULT_DISPLAY) }

    override fun readBaseDensity(): Int = call { getBaseDisplayDensity(Display.DEFAULT_DISPLAY) }

    override fun setForcedDensity(density: Int) {
        call { setForcedDisplayDensityForUser(Display.DEFAULT_DISPLAY, density, userId) }
    }

    override fun clearForcedDensity() {
        call { clearForcedDisplayDensityForUser(Display.DEFAULT_DISPLAY, userId) }
    }

    private inline fun <T> call(block: IWindowManager.() -> T): T {
        val manager = windowManager()
            ?: throw RpcException(
                ErrorCode.UNAVAILABLE,
                "the window manager is unavailable from Companion or Primary",
            )
        return try {
            manager.block()
        } catch (failure: RemoteException) {
            throw RpcException(
                ErrorCode.DISCONNECTED,
                "the window manager call failed: ${failure.describe()}",
                failure,
            )
        } catch (failure: SecurityException) {
            throw RpcException(
                ErrorCode.PERMISSION_DENIED,
                "the window manager refused: ${failure.describe()}",
                failure,
            )
        } catch (failure: IllegalArgumentException) {
            throw RpcException(ErrorCode.BAD_REQUEST, "bad window manager arguments: ${failure.describe()}", failure)
        } catch (failure: LinkageError) {
            throw RpcException(
                ErrorCode.INTERNAL,
                "the window manager binder changed shape: ${failure.describe()}",
                failure,
            )
        } catch (failure: RuntimeException) {
            throw RpcException(ErrorCode.INTERNAL, "the window manager call failed: ${failure.describe()}", failure)
        }
    }
}
