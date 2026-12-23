package app.tekit.daemon

import android.os.Process
import android.util.Log
import app.tekit.protocol.describe
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Leaves the per-process cgroup inherited from the launcher.
 *
 * Android kills a process together with its `uid_<uid>/pid_<pid>` group and freezes cached apps per
 * group, so a daemon started from the engineering-mode process would die or freeze with it;
 * `setsid()` does not change the cgroup. The daemon moves into the existing `uid_<uid>` parent
 * group, which is outside the platform's `pid_<pid>` kill group. The parent already exists, and
 * the engineering-mode domain can write an existing cgroup file, so no cgroup directory is
 * created. This is best effort: failure only means the daemon keeps the launcher's lifetime, so
 * [detach] never throws and reports whether every pid group hierarchy it found was left. A partial
 * move, or no move at all, counts as failure, so the caller does not remove the engineering-mode
 * task while the daemon is still in one of the launcher's groups.
 */
internal object CgroupDetach {
    data class Move(val source: String, val target: String)

    fun detach(): Boolean {
        val moves = try {
            plan(File(SELF_CGROUP).readText(), File(SELF_MOUNTINFO).readText())
        } catch (failure: IOException) {
            Log.e(TAG, "cannot read the process cgroups: ${failure.describe()}", failure)
            return false
        } catch (failure: SecurityException) {
            Log.e(TAG, "cannot read the process cgroups: ${failure.describe()}", failure)
            return false
        }
        if (moves.isEmpty()) {
            Log.i(TAG, "the process is not in a pid cgroup")
            return false
        }
        val pid = Process.myPid().toString().toByteArray()
        var moved = 0
        for (move in moves) {
            try {
                val target = File(move.target)
                // The target is the existing uid_<uid> parent. Writing an existing cgroup.procs
                // needs cgroup:file write and cgroup:dir search, which the engineering-mode
                // domain has; creating a sibling would also need cgroup:dir add_name and create.
                RandomAccessFile(File(target, PROCS), "rw").use { it.write(pid) }
                moved++
                Log.i(TAG, "left cgroup ${move.source} for ${move.target}")
            } catch (failure: IOException) {
                Log.w(
                    TAG,
                    "cannot leave cgroup ${move.source} for ${move.target}: ${failure.describe()}",
                    failure,
                )
            } catch (failure: SecurityException) {
                Log.w(
                    TAG,
                    "cannot leave cgroup ${move.source} for ${move.target}: ${failure.describe()}",
                    failure,
                )
            }
        }
        return moved == moves.size
    }

    /**
     * Plans one move for every hierarchy in which the process sits in a `pid_<n>` group.
     * [cgroups] is `/proc/self/cgroup`, [mountinfo] is `/proc/self/mountinfo`.
     */
    fun plan(cgroups: String, mountinfo: String): List<Move> {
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
                target = base + relative.substringBeforeLast('/'),
            )
        }.toList()
    }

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

    private const val TAG = "tekit-daemon"
    private const val SELF_CGROUP = "/proc/self/cgroup"
    private const val SELF_MOUNTINFO = "/proc/self/mountinfo"
    private const val PROCS = "cgroup.procs"
    private const val CGROUP1 = "cgroup"
    private const val CGROUP2 = "cgroup2"
    private val PID_GROUP = Regex("pid_[0-9]+")
}
