package app.tekit.daemon.update

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class StagedApkTest {
    @Test
    fun acceptsTheInstalledVersionAndANewerOne() {
        StagedApk.checkPackage("app.tekit")
        StagedApk.checkReplacement(55, 55, sameSigners = true)
        StagedApk.checkReplacement(56, 55, sameSigners = true)
    }

    @Test
    fun rejectsAnotherPackage() {
        assertRejected { StagedApk.checkPackage("com.example.other") }
    }

    @Test
    fun rejectsAnOlderVersion() {
        assertRejected { StagedApk.checkReplacement(54, 55, sameSigners = true) }
    }

    @Test
    fun rejectsADifferentSignerSet() {
        assertRejected { StagedApk.checkReplacement(55, 55, sameSigners = false) }
    }

    private fun assertRejected(verify: () -> Unit) {
        assertEquals(ErrorCode.BAD_REQUEST, assertThrows(RpcException::class.java) { verify() }.code)
    }
}
