package app.tekit.daemon

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.util.Log
import java.io.IOException

/**
 * One daemon per device. The abstract socket is held for the process lifetime; a new deployment can
 * ask the current holder to yield by connecting and writing 0x59.
 */
internal class DaemonLock private constructor(private val server: LocalServerSocket) {
    fun close() {
        runCatching { server.close() }
    }

    private fun acceptLoop() {
        while (true) {
            val socket: LocalSocket = try {
                server.accept()
            } catch (failure: IOException) {
                return
            }
            try {
                val command = socket.inputStream.read()
                if (command == YIELD) {
                    Log.i(TAG, "yielding the daemon slot")
                    close()
                    android.os.Process.killProcess(android.os.Process.myPid())
                }
            } catch (failure: IOException) {
                Log.w(TAG, "could not read the daemon control socket", failure)
            } finally {
                runCatching { socket.close() }
            }
        }
    }

    companion object {
        private const val TAG = "tekit-daemon"
        private const val NAME = "app.tekit.daemon"
        private const val YIELD = 0x59

        fun acquire(): DaemonLock? {
            val server = try {
                LocalServerSocket(NAME)
            } catch (failure: IOException) {
                Log.w(TAG, "another daemon already holds $NAME")
                return null
            }
            val lock = DaemonLock(server)
            Thread({ lock.acceptLoop() }, "daemon-lock").start()
            return lock
        }
    }
}
