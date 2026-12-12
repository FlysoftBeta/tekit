package app.tekit.daemon.core

import android.util.Log
import java.io.File

/**
 * Moves the daemon out of the engineering-mode command's process group. Android kills or freezes a
 * process by its cgroup, so staying in the command's pid_ group would tie the daemon's lifetime to
 * the UI that started it.
 */
internal object CgroupDetach {
    private const val TAG = "tekit-daemon"

    fun detach(name: String) {
        val pid = android.os.Process.myPid()
        val mounts = runCatching { File("/proc/self/mountinfo").readLines() }.getOrDefault(emptyList())
        val cgroups = runCatching { File("/proc/self/cgroup").readLines() }.getOrDefault(emptyList())
        for (line in cgroups) {
            val path = line.substringAfterLast(':', "").trim()
            if (!path.endsWith("/pid_$pid")) continue
            for (mount in mounts) {
                val mountPoint = cgroupMountPoint(mount) ?: continue
                val current = File(mountPoint, path.trimStart('/'))
                if (!current.exists()) continue
                val target = File(current.parentFile, name)
                try {
                    target.mkdirs()
                    File(target, "cgroup.procs").writeText(pid.toString())
                    Log.i(TAG, "moved to cgroup ${target.path}")
                } catch (failure: Exception) {
                    Log.w(TAG, "could not move to cgroup ${target.path}", failure)
                }
                break
            }
        }
    }

    private fun cgroupMountPoint(line: String): String? {
        val fields = line.split(' ')
        val separator = fields.indexOf("-")
        if (separator < 0 || fields.size <= separator + 1) return null
        val fsType = fields[separator + 1]
        if (fsType != "cgroup" && fsType != "cgroup2") return null
        return fields.getOrNull(4)
    }
}
