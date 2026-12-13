package app.tekit.rewriter

/**
 * The five local-policy overrides, one per OEM endpoint. A route is enabled only while
 * [RewriterPolicy.useLocalPolicy] is true and its own switch is true.
 */
data class LocalPolicy(
    val teaManage: Boolean = false,
    val userStrategy: Boolean = false,
    val devStrategy: Boolean = false,
    val wobSite: Boolean = false,
    val appSite: Boolean = false,
)

/**
 * One immutable snapshot of everything the server needs from the App/VPN. A new snapshot is
 * published on every settings change; the server reads the current one for each request.
 *
 * [hiddenPackages] are the managed and pending packages. tekit itself is added by the rules, so the
 * publisher does not have to include it.
 */
data class RewriterPolicy(
    val blockTelemetry: Boolean = false,
    val useLocalPolicy: Boolean = false,
    val localPolicy: LocalPolicy = LocalPolicy(),
    val hiddenPackages: List<String> = emptyList(),
    /**
     * True while the publisher's local-admin window is open; the rules then answer the OEM admin's
     * verify-code and send-message requests locally. The publisher owns the window and the rules
     * close it through the `onCheckServed` callback passed to
     * [app.tekit.rewriter.rules.Rules.create].
     */
    val localAdmin: Boolean = false,
)
