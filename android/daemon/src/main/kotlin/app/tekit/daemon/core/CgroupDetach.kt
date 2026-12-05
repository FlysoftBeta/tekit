package app.tekit.daemon.core

import android.util.Log
import app.tekit.protocol.describe
import java.io.File
import java.io.IOException

/**
 * Moves the process out of the per-process cgroup it inherited from its launcher. Android kills a
 * process together with its whole `uid_<uid>/pid_<pid>` group (AMS on force-stop, init when it
 * stops a service) and freezes cached apps per group, so a daemon exec'd from the engineering-mode
 * App or the command service would die or freeze with it; `setsid()` does not change the cgroup.
 * The daemon moves into a sibling group named after itself under the same `uid_<uid>` directory,
 * which no part of the platform kills or freezes. The cgroup directories are owned by system, so
 * uid 1000 and root can both do this; other app uids cannot.
 *
 * tekrootd carries the same logic in `cgroup.c`.
 */
internal object CgroupDetach {
    data class Move(val source: String, val target: String)

    private data class Mount(
        val root: String,
        val point: String,
        val type: String,
        val options: Set<String>,
    ) {
        fun serves(controllers: String): Boolean = if (controllers.isEmpty()) {
            type == CGROUP2
        } else {
            type == CGROUP1 && controllers.split(',').all { it in options }
        }
    }

    fun detach(name: String) {
        val moves = try {
            plan(File(SELF_CGROUP).readText(), File(SELF_MOUNTINFO).readText(), name)
        } catch (failure: IOException) {
            Log.e(TAG, "cannot read the process cgroups: ${failure.describe()}", failure)
            return
        }
        val pid = android.os.Process.myPid().toString()
        for (move in moves) {
            try {
                val target = File(move.target)
                if (!target.mkdir() && !target.isDirectory) {
                    throw IOException("cannot create ${move.target}")
                }
                File(target, PROCS).writeText(pid)
                Log.i(TAG, "left cgroup ${move.source} for ${move.target}")
            } catch (failure: IOException) {
                Log.e(
                    TAG,
                    "cannot leave cgroup ${move.source} for ${move.target}: ${failure.describe()}; " +
                        "the process is killed and frozen together with that group",
                    failure,
                )
            }
        }
    }

    /**
     * Plans one move for every hierarchy in which the process sits in a `pid_<n>` group.
     * [cgroups] is `/proc/self/cgroup`, [mountinfo] is `/proc/self/mountinfo`.
     */
    fun plan(cgroups: String, mountinfo: String, name: String): List<Move> {
        val mounts = mountinfo.lineSequence().mapNotNull(::parseMount).toList()
        return cgroups.lineSequence().mapNotNull { line ->
            val fields = line.split(':', limit = 3)
            if (fields.size != 3) return@mapNotNull null
            val controllers = fields[1]
            val path = fields[2]
            if (!PID_GROUP.matches(path.substringAfterLast('/'))) return@mapNotNull null
            val mount = mounts.firstOrNull { mount ->
                mount.serves(controllers) &&
                    (mount.root == "/" || path.startsWith(mount.root + "/"))
            } ?: return@mapNotNull null
            val relative = if (mount.root == "/") path else path.removePrefix(mount.root)
            val base = mount.point.trimEnd('/')
            Move(
                source = base + relative,
                target = base + relative.substringBeforeLast('/') + "/" + name,
            )
        }.toList()
    }

    private fun parseMount(line: String): Mount? {
        val fields = line.split(' ')
        val separator = fields.indexOf("-")
        if (separator < 6 || fields.size < separator + 4) return null
        return Mount(
            root = fields[3],
            point = fields[4],
            type = fields[separator + 1],
            options = fields[separator + 3].split(',').toSet(),
        )
    }

    private const val TAG = "teksystemd"
    private const val SELF_CGROUP = "/proc/self/cgroup"
    private const val SELF_MOUNTINFO = "/proc/self/mountinfo"
    private const val PROCS = "cgroup.procs"
    private const val CGROUP1 = "cgroup"
    private const val CGROUP2 = "cgroup2"
    private val PID_GROUP = Regex("pid_[0-9]+")
}
