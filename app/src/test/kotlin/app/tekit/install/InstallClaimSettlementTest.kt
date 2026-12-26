package app.tekit.install

import app.tekit.state.AppState
import app.tekit.state.InstallClaim
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class InstallClaimSettlementTest {
    private val now = 10_000_000L
    private val claim = InstallClaim("com.example.app", versionCode = 12, claimedAt = now - 1_000L)

    @Test
    fun `a new install records intent and ownership scope together`() {
        val state = AppState().beginInstall(claim)

        assertEquals(listOf(claim), state.installClaims)
        assertEquals(listOf(claim.packageName), state.mdmScope)
        assertTrue(state.managedApps.isEmpty())
    }

    @Test
    fun `a retry cannot replace a claim that is still open`() {
        val state = AppState().beginInstall(claim)

        assertThrows(InstallPackageException::class.java) {
            state.beginInstall(claim.copy(versionCode = 13, claimedAt = now))
        }
        assertEquals(listOf(claim), state.installClaims)
    }

    @Test
    fun `an installed target becomes managed and settles its claim`() {
        val settlement = settle(claim, ClaimedPackage.Installed(12))

        assertEquals(listOf("com.example.app"), settlement.managed)
        assertEquals(listOf(claim), settlement.settled)
        assertTrue(settlement.kept.isEmpty())
    }

    @Test
    fun `a newer installed version also fulfils the claim`() {
        val settlement = settle(claim, ClaimedPackage.Installed(13))

        assertEquals(listOf("com.example.app"), settlement.managed)
        assertEquals(listOf(claim), settlement.settled)
    }

    @Test
    fun `a missing package keeps a young claim`() {
        val settlement = settle(claim, ClaimedPackage.Missing)

        assertTrue(settlement.managed.isEmpty())
        assertTrue(settlement.settled.isEmpty())
        assertEquals(listOf(claim), settlement.kept)
    }

    @Test
    fun `a missing package drops an expired claim`() {
        val expired = claim.copy(claimedAt = now - InstallClaimSettlement.CLAIM_TTL_MS)

        val settlement = settle(expired, ClaimedPackage.Missing)

        assertTrue(settlement.managed.isEmpty())
        assertEquals(listOf(expired), settlement.settled)
        assertTrue(settlement.kept.isEmpty())
    }

    @Test
    fun `the claim expires exactly at the ttl`() {
        val boundary = claim.copy(claimedAt = now - InstallClaimSettlement.CLAIM_TTL_MS)

        assertTrue(settle(boundary, ClaimedPackage.Missing).settled.isNotEmpty())
        assertTrue(
            settle(boundary.copy(claimedAt = boundary.claimedAt + 1), ClaimedPackage.Missing)
                .kept
                .isNotEmpty(),
        )
    }

    @Test
    fun `a lower installed version keeps a young claim`() {
        val settlement = settle(claim, ClaimedPackage.Installed(11))

        assertTrue(settlement.managed.isEmpty())
        assertEquals(listOf(claim), settlement.kept)
    }

    @Test
    fun `a lower installed version drops an expired claim`() {
        val expired = claim.copy(claimedAt = now - InstallClaimSettlement.CLAIM_TTL_MS - 1)

        val settlement = settle(expired, ClaimedPackage.Installed(11))

        assertTrue(settlement.managed.isEmpty())
        assertEquals(listOf(expired), settlement.settled)
    }

    @Test
    fun `an unknown install keeps the claim even when it is old`() {
        val expired = claim.copy(claimedAt = now - InstallClaimSettlement.CLAIM_TTL_MS - 1)

        val settlement = settle(expired, ClaimedPackage.Unknown)

        assertTrue(settlement.settled.isEmpty())
        assertEquals(listOf(expired), settlement.kept)
    }

    @Test
    fun `one claim per package is decided`() {
        val duplicate = claim.copy(versionCode = 13, claimedAt = now)
        val settlement =
            InstallClaimSettlement.settle(
                claims = listOf(claim, duplicate),
                now = now,
                installed = { ClaimedPackage.Installed(12) },
            )

        assertEquals(listOf("com.example.app"), settlement.managed)
        assertEquals(listOf(claim), settlement.settled)
    }

    private fun settle(claim: InstallClaim, installed: ClaimedPackage): ClaimSettlement =
        InstallClaimSettlement.settle(
            claims = listOf(claim),
            now = now,
            installed = { installed },
        )
}
