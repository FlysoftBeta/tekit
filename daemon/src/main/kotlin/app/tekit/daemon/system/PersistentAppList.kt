package app.tekit.daemon.system

/** Returns a replacement only when the provider list needs to change. */
internal fun reconcilePersistentAppList(
    current: String?,
    disabled: Set<String>,
    desired: Set<String>,
    updating: Set<String>,
    canAdd: (String) -> Boolean,
): String? {
    val missing = desired - ListCodec.values(current, ',').toSet() - updating
    val trimmed = ListCodec.remove(current, disabled, ',')
    return ListCodec.merge(trimmed ?: current, missing.filter(canAdd), ',') ?: trimmed
}
