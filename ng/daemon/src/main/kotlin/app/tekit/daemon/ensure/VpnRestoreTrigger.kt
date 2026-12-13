package app.tekit.daemon.ensure

/**
 * Whether a policy push must run the one-shot VPN restore.
 *
 * The restore runs when the policy turns the VPN off, including the first push: before it, the
 * default enabled policy has already written tekit's always-on VPN state. A repeated push with the
 * VPN already off does not restore again; only an explicit repair retries a failed restore.
 */
internal fun shouldRestoreVpn(previousEnabled: Boolean?, enabled: Boolean): Boolean =
    !enabled && previousEnabled != false
