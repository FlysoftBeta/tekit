package app.tekit.install

import app.tekit.protocol.describe
import app.tekit.state.AppState
import app.tekit.state.InstallClaim
import kotlinx.coroutines.CancellationException

/** Records an install intent. An open claim must first be settled against PackageManager. */
internal fun AppState.beginInstall(claim: InstallClaim): AppState {
    if (installClaims.any { it.packageName == claim.packageName }) {
        throw InstallPackageException("${claim.packageName} 上次的安装结果待核对，请刷新应用状态后再试")
    }
    return copy(
        mdmScope = if (claim.packageName in mdmScope) mdmScope else mdmScope + claim.packageName,
        installClaims = installClaims + claim,
    )
}

/** Reports an App-side write failure separately from the daemon's confirmed install. */
internal fun saveInstalledResult(label: String, save: () -> Unit) {
    try {
        save()
    } catch (failure: CancellationException) {
        throw failure
    } catch (failure: Exception) {
        throw InstallPackageException(
            "$label 的 APK 已安装，应用状态保存失败，安装记录待核对：${failure.describe()}",
            failure,
        )
    }
}

/** What the PackageManager knows about one claimed package. */
internal sealed interface ClaimedPackage {
    data class Installed(val versionCode: Int) : ClaimedPackage

    data object Missing : ClaimedPackage

    /** The query itself failed; the claim must not be judged on an unknown install. */
    data object Unknown : ClaimedPackage
}

/** The claims one reconcile pass resolves and the ones that stay open. */
internal data class ClaimSettlement(
    /** Packages whose install reached the target; they join `managedApps`. */
    val managed: List<String>,
    /** Claims this pass resolves; they leave `installClaims`. */
    val settled: List<InstallClaim>,
    /** Claims that stay open; their packages stay in `mdmScope`. */
    val kept: List<InstallClaim>,
)

/**
 * Decides what one persisted [InstallClaim] means now that a daemon is attached again.
 *
 * The installed version is the only proof of a successful install. A package below the target (or
 * absent) keeps its claim only while the install could still be running; after [CLAIM_TTL_MS] the
 * claim is dropped so `mdm.reconcile` can clean up its row. A failed PackageManager query keeps the
 * claim, because an unknown install is not a failed one. Pure: the caller supplies the clock and the
 * PackageManager answer.
 */
internal object InstallClaimSettlement {
    /** The daemon's install timeout is minutes, so a claim older than this cannot still be running. */
    const val CLAIM_TTL_MS = 10 * 60 * 1000L

    fun settle(
        claims: List<InstallClaim>,
        now: Long,
        installed: (String) -> ClaimedPackage,
    ): ClaimSettlement {
        val managed = mutableListOf<String>()
        val settled = mutableListOf<InstallClaim>()
        val kept = mutableListOf<InstallClaim>()
        for (claim in claims.distinctBy { it.packageName }) {
            when (val actual = installed(claim.packageName)) {
                is ClaimedPackage.Installed ->
                    when {
                        claim.versionCode > 0 && actual.versionCode >= claim.versionCode -> {
                            managed += claim.packageName
                            settled += claim
                        }
                        isExpired(claim, now) -> settled += claim
                        else -> kept += claim
                    }
                ClaimedPackage.Missing ->
                    if (isExpired(claim, now)) {
                        settled += claim
                    } else {
                        kept += claim
                    }
                ClaimedPackage.Unknown -> kept += claim
            }
        }
        return ClaimSettlement(managed.distinct(), settled, kept)
    }

    private fun isExpired(
        claim: InstallClaim,
        now: Long,
    ): Boolean = now - claim.claimedAt >= CLAIM_TTL_MS
}
