package app.tekit.ui

import androidx.compose.ui.graphics.ImageBitmap
import app.tekit.R
import app.tekit.primary.apps.PackageVersion
import app.tekit.primary.apps.Split
import app.tekit.primary.apps.SplitKind
import app.tekit.primary.apps.SplitPlan
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Test

class InstallTargetTest {
    @Test
    fun profileOffersInstallAndRetry() {
        val facts = packageFacts()
        assertEquals(
            listOf(InstallButton(R.string.install_action_install, InstallAction.Install), cancel),
            InstallMode.PROFILE.buttons(InstallUiState.Ready(facts)),
        )
        assertEquals(
            listOf(InstallButton(R.string.install_retry, InstallAction.Install), close),
            InstallMode.PROFILE.buttons(InstallUiState.InstallFailed(facts, "cancelled", cancelled = true)),
        )
        assertEquals(
            listOf(finish),
            InstallMode.PROFILE.buttons(InstallUiState.ProfileInstallUnconfirmed(facts)),
        )
    }

    @Test
    fun outsideInstallAndRegistrationAreSeparateAndRequireDaemon() {
        val ready = InstallUiState.Ready(packageFacts())
        assertEquals(
            listOf(
                InstallButton(R.string.install_action_install, InstallAction.Install),
                InstallButton(R.string.apps_register, InstallAction.Register),
                cancel,
            ),
            InstallMode.OUTSIDE_READY.buttons(ready),
        )
        assertEquals(
            listOf(InstallButton(R.string.install_open_tekit, InstallAction.OpenTekit), cancel),
            InstallMode.OUTSIDE_OFFLINE.buttons(ready),
        )
    }

    @Test
    fun outsideRegistrationConfirmationCanBeCancelledWhileOffline() {
        val confirmation = InstallUiState.ConfirmRegistration(packageFacts())
        val cancelConfirmation = InstallButton(R.string.cancel, InstallAction.Review)
        assertEquals(
            listOf(
                InstallButton(R.string.apps_register_confirm_action, InstallAction.ConfirmRegistration),
                cancelConfirmation,
            ),
            InstallMode.OUTSIDE_READY.buttons(confirmation),
        )
        assertEquals(listOf(cancelConfirmation), InstallMode.OUTSIDE_OFFLINE.buttons(confirmation))
    }

    @Test
    fun outsideFailuresRetryTheirOwnOperationAndAllowSplitChangesWhileOffline() {
        val split = Split("config.zh", SplitKind.LANGUAGE, owner = "", qualifier = "zh")
        val facts = packageFacts(SplitPlan(listOf(split), setOf(split.name)))
        val review = InstallButton(R.string.apps_review_package, InstallAction.Review)
        val changeSplits = InstallButton(R.string.install_splits_change, InstallAction.ChangeSplits)
        val installFailed = InstallUiState.InstallFailed(facts, "install failed")
        val registrationFailed = InstallUiState.RegistrationFailed(facts, "registration failed")
        assertEquals(
            listOf(InstallButton(R.string.install_retry, InstallAction.Install), review, changeSplits, close),
            InstallMode.OUTSIDE_READY.buttons(installFailed),
        )
        assertEquals(
            listOf(InstallButton(R.string.install_retry, InstallAction.Register), review, changeSplits, close),
            InstallMode.OUTSIDE_READY.buttons(registrationFailed),
        )
        assertEquals(listOf(changeSplits, close), InstallMode.OUTSIDE_OFFLINE.buttons(installFailed))
        assertEquals(listOf(changeSplits, close), InstallMode.OUTSIDE_OFFLINE.buttons(registrationFailed))
    }

    @Test
    fun outsideRegistrationCanBeReviewedAndPendingInstallCanOnlyBeClosed() {
        val facts = packageFacts()
        assertEquals(
            listOf(InstallButton(R.string.apps_review_package, InstallAction.Review), finish),
            InstallMode.OUTSIDE_OFFLINE.buttons(InstallUiState.Registered(facts)),
        )
        assertEquals(
            listOf(close),
            InstallMode.OUTSIDE_READY.buttons(InstallUiState.OutsideInstallPending(facts, "pending")),
        )
    }

    private fun packageFacts(plan: SplitPlan = SplitPlan.NONE) = InstallFacts(
        packageName = "example.app",
        label = "Example",
        icon = Proxy.newProxyInstance(
            ImageBitmap::class.java.classLoader,
            arrayOf(ImageBitmap::class.java),
        ) { _, method, _ -> error("Unexpected bitmap call: ${method.name}") } as ImageBitmap,
        seed = 0,
        version = PackageVersion("1.0", 1),
        current = null,
        outsideVersionUnknown = false,
        baseSize = 10,
        plan = plan,
        splitSizes = plan.splits.associate { it.name to 1L },
        expansionSize = 0,
    )

    private companion object {
        val cancel = InstallButton(R.string.cancel, InstallAction.Close)
        val close = InstallButton(R.string.install_close, InstallAction.Close)
        val finish = InstallButton(R.string.install_finish, InstallAction.Close)
    }
}
