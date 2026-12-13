package app.tekit.daemon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CgroupDetachTest {
    @Test
    fun plansOneMovePerPidGroupHierarchy() {
        val moves = CgroupDetach.plan(CGROUPS, MOUNTINFO, "tekit-daemon")

        assertEquals(
            listOf(
                CgroupDetach.Move(
                    source = "/sys/fs/cgroup/cpu,cpuacct/uid_1000/pid_4321",
                    target = "/sys/fs/cgroup/cpu,cpuacct/uid_1000/tekit-daemon",
                ),
                CgroupDetach.Move(
                    source = "/sys/fs/cgroup/memory/uid_1000/pid_4321",
                    target = "/sys/fs/cgroup/memory/uid_1000/tekit-daemon",
                ),
                CgroupDetach.Move(
                    source = "/sys/fs/cgroup/uid_1000/pid_4321",
                    target = "/sys/fs/cgroup/uid_1000/tekit-daemon",
                ),
            ),
            moves,
        )
    }

    @Test
    fun ignoresGroupsThatAreNotPidGroups() {
        val moves = CgroupDetach.plan(
            "4:cpu,cpuacct:/uid_1000/top-app\n0::/uid_1000/top-app\n",
            MOUNTINFO,
            "tekit-daemon",
        )

        assertTrue(moves.isEmpty())
    }

    @Test
    fun skipsAHierarchyWithoutAMatchingMount() {
        val moves = CgroupDetach.plan(
            "4:cpuset:/uid_1000/pid_4321\n",
            MOUNTINFO,
            "tekit-daemon",
        )

        assertTrue(moves.isEmpty())
    }

    @Test
    fun aNonRootMountRootIsRemovedFromTheTarget() {
        val moves = CgroupDetach.plan(
            "4:cpu:/uid_1000/pid_1\n",
            "200 1 0:40 /uid_1000 /sys/fs/cgroup/cpu rw,nosuid,nodev,noexec,relatime " +
                "- cgroup cgroup rw,cpu\n",
            "tekit-daemon",
        )

        assertEquals(
            listOf(
                CgroupDetach.Move(
                    source = "/sys/fs/cgroup/cpu/pid_1",
                    target = "/sys/fs/cgroup/cpu/tekit-daemon",
                ),
            ),
            moves,
        )
    }

    private companion object {
        const val CGROUPS =
            "4:cpu,cpuacct:/uid_1000/pid_4321\n" +
                "3:memory:/uid_1000/pid_4321\n" +
                "0::/uid_1000/pid_4321\n"

        const val MOUNTINFO =
            "100 1 0:30 / /sys/fs/cgroup/cpu,cpuacct rw,nosuid,nodev,noexec,relatime " +
                "- cgroup cgroup rw,cpu,cpuacct\n" +
                "101 1 0:31 / /sys/fs/cgroup/memory rw,nosuid,nodev,noexec,relatime " +
                "- cgroup cgroup rw,memory\n" +
                "102 1 0:32 / /sys/fs/cgroup rw,nosuid,nodev,noexec,relatime " +
                "- cgroup2 cgroup2 rw\n"
    }
}
