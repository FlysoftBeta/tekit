package app.tekit.daemon.system

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import org.junit.Assert.assertEquals
import org.junit.Test

class UsbDebuggingTest {
    @Test
    fun explicitDisableClearsTheHelperPolicyAndTurnsOffAdb() {
        val writes = mutableListOf<String>()
        val usb = UsbDebugging(
            setHelperPolicy = { writes += "helper:$it" },
            setAdbEnabled = {
                writes += "adb:$it"
                true
            },
        )

        usb.reconcile(false)

        assertEquals(listOf("helper:false", "adb:false"), writes)
    }

    @Test
    fun releasingTheHelperPolicyDoesNotWriteAdbEnabled() {
        val writes = mutableListOf<Boolean>()
        val usb = UsbDebugging(
            setHelperPolicy = { writes += it },
            setAdbEnabled = { error("release must not write adb_enabled") },
        )

        usb.release()

        assertEquals(listOf(false), writes)
    }

    @Test
    fun aLaterPassRetriesAnUnconfirmedAdbSetting() {
        val helperWrites = mutableListOf<Boolean>()
        val adbWrites = mutableListOf<Boolean>()
        val usb = UsbDebugging(
            setHelperPolicy = { helperWrites += it },
            setAdbEnabled = {
                adbWrites += it
                adbWrites.size > 1
            },
        )

        val failure = runCatching { usb.reconcile(true) }.exceptionOrNull() as? RpcException
        assertEquals(ErrorCode.UNAVAILABLE, failure?.code)
        usb.reconcile(true)

        assertEquals(listOf(true, true), helperWrites)
        assertEquals(listOf(true, true), adbWrites)
    }
}
