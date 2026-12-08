package app.tekit.daemon.boot

import app.tekit.daemon.core.SystemdProcess

/**
 * Teksystemd's deployment-time entrypoint, started by `<release>/teksystemd boot`. It shares the
 * runtime with the ordinary daemon and only adds the deployment state machine.
 */
object TekbootMain {
    @JvmStatic
    fun main(args: Array<String>) {
        SystemdProcess.start("boot") { scope, runtime ->
            Tekboot(scope, runtime).start()
        }
    }
}
