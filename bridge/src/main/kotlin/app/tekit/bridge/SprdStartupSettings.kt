package app.tekit.bridge

import android.os.Build
import android.os.ServiceManager
import android.os.sprdpower.IPowerManagerEx

/** Per-app launch and lock-screen cleanup rules in the C8's SPRD power service. */
class SprdStartupSettings private constructor(private val power: IPowerManagerEx) {
    /** Values of AppPowerSaveConfig.ConfigType on the Android 9 C8. */
    enum class Rule(internal val configType: Int) {
        AUTO_LAUNCH(4),
        SECONDARY_LAUNCH(5),
        LOCKSCREEN_CLEANUP(6),
    }

    fun isAllowlisted(packageName: String, rule: Rule): Boolean =
        power.getAppPowerSaveConfigWithType(packageName, rule.configType) == NO_OPTIMIZE

    /** Requests only missing rules and returns the rules whose writes SPRD rejected. */
    fun allowlistMissing(packageName: String): List<Rule> = buildList {
        for (rule in Rule.entries) {
            if (!isAllowlisted(packageName, rule) &&
                !power.setAppPowerSaveConfigWithType(packageName, rule.configType, NO_OPTIMIZE)
            ) {
                add(rule)
            }
        }
    }

    companion object {
        private const val NO_OPTIMIZE = 2

        val supported: Boolean
            get() = Build.VERSION.SDK_INT == Build.VERSION_CODES.P &&
                Build.MODEL == "CB-C8-STU" && Build.HARDWARE == "ud710_21c10"

        fun connect(): SprdStartupSettings? =
            IPowerManagerEx.Stub.asInterface(ServiceManager.getService("power_ex"))
                ?.let(::SprdStartupSettings)
    }
}
