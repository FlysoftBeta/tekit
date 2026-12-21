package app.tekit.primary.mdm

import app.tekit.primary.apps.InstallPackageException
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import org.junit.Assert.assertEquals
import org.junit.Test

class PrimaryCatalogueTest {
    @Test
    fun deletionFailureDistinguishesTheRpcOutcomeFromRecordWriteFailure() {
        assertEquals(
            OutsideRegistrationDeletionFailure.Failed("no ready session"),
            outsideRegistrationDeletionFailure(RpcException(ErrorCode.UNAVAILABLE, "no ready session")),
        )
        assertEquals(
            OutsideRegistrationDeletionFailure.Unconfirmed("no confirmed deletion"),
            outsideRegistrationDeletionFailure(RpcException(ErrorCode.TIMEOUT, "no confirmed deletion")),
        )
        assertEquals(
            OutsideRegistrationDeletionFailure.RecordWriteFailed("row deleted but could not save the local record"),
            outsideRegistrationDeletionFailure(InstallPackageException("row deleted but could not save the local record")),
        )
    }
}
