package app.tekit.daemon.core

import app.tekit.daemon.core.CgroupDetach.Move
import org.junit.Assert.assertEquals
import org.junit.Test

class CgroupDetachTest {
    @Test
    fun `cgroup v2 pid group moves to a sibling under the same uid`() {
        val cgroups = """
            3:cpuset:/background
            2:cpu:/background
            1:blkio:/background
            0::/system/uid_1000/pid_1203
        """.trimIndent()
        val mountinfo = """
            54 36 0:26 / /dev/blkio rw,nosuid,nodev,noexec,relatime shared:16 - cgroup none rw,blkio
            56 39 0:27 / /sys/fs/cgroup rw,nosuid,nodev,noexec,relatime shared:17 - cgroup2 none rw,memory_recursiveprot
            58 36 0:28 / /dev/cpuctl rw,nosuid,nodev,noexec,relatime shared:18 - cgroup none rw,cpu
        """.trimIndent()
        assertEquals(
            listOf(
                Move(
                    "/sys/fs/cgroup/system/uid_1000/pid_1203",
                    "/sys/fs/cgroup/system/uid_1000/teksystemd",
                ),
            ),
            CgroupDetach.plan(cgroups, mountinfo, "teksystemd"),
        )
    }

    @Test
    fun `cgroup v1 pid groups are matched by their controllers`() {
        val cgroups = """
            4:memory:/apps/uid_1000/pid_77
            3:cpuacct:/uid_1000/pid_77
            2:cpu:/foreground
        """.trimIndent()
        val mountinfo = """
            20 1 0:20 / /acct rw,relatime - cgroup none rw,cpuacct
            21 1 0:21 / /dev/memcg rw,relatime - cgroup none rw,memory
            22 1 0:22 / /dev/cpuctl rw,relatime - cgroup none rw,cpu
        """.trimIndent()
        assertEquals(
            listOf(
                Move("/dev/memcg/apps/uid_1000/pid_77", "/dev/memcg/apps/uid_1000/teksystemd"),
                Move("/acct/uid_1000/pid_77", "/acct/uid_1000/teksystemd"),
            ),
            CgroupDetach.plan(cgroups, mountinfo, "teksystemd"),
        )
    }

    @Test
    fun `a process outside any pid group plans nothing`() {
        val mountinfo = "56 39 0:27 / /sys/fs/cgroup rw shared:17 - cgroup2 none rw"
        assertEquals(
            emptyList<Move>(),
            CgroupDetach.plan("0::/system/uid_1000/teksystemd", mountinfo, "teksystemd"),
        )
    }
}
