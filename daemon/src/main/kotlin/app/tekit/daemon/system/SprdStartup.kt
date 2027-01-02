package app.tekit.daemon.system

import app.tekit.bridge.SprdStartupSettings
import app.tekit.protocol.Endpoints
import app.tekit.protocol.SprdStartupStatus

/** Maintains and reads Main's vendor startup allowlists. */
internal object SprdStartup {
    fun reconcile() {
        if (!SprdStartupSettings.supported) return
        val settings = SprdStartupSettings.connect() ?: return
        val rejected = settings.allowlistMissing(Endpoints.APP_PACKAGE)
        check(rejected.isEmpty()) { "SPRD rejected allowlist requests: ${rejected.joinToString()}" }
    }

    fun status(): SprdStartupStatus {
        val settings = if (SprdStartupSettings.supported) {
            runCatching { SprdStartupSettings.connect() }.getOrNull()
        } else {
            null
        }
        fun allowed(rule: SprdStartupSettings.Rule): Boolean? =
            runCatching { settings?.isAllowlisted(Endpoints.APP_PACKAGE, rule) }.getOrNull()

        return SprdStartupStatus(
            autoLaunch = allowed(SprdStartupSettings.Rule.AUTO_LAUNCH),
            secondaryLaunch = allowed(SprdStartupSettings.Rule.SECONDARY_LAUNCH),
            lockscreenCleanupExempt = allowed(SprdStartupSettings.Rule.LOCKSCREEN_CLEANUP),
        )
    }
}
