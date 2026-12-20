package app.tekit.primary.update

import app.tekit.primary.PrimaryState
import app.tekit.protocol.UpdatePhase
import app.tekit.protocol.describe
import app.tekit.state.UpdateState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Settles a persisted update from the installed managed App version or the daemon's success. */
internal class UpdateRecovery(
    private val record: PrimaryState,
    private val scope: CoroutineScope,
    private val installedVersionCode: () -> Int,
    private val publish: (String) -> Unit,
    private val reportError: (String) -> Unit,
) {
    private var settleJob: Job? = null

    fun recover() = recover(record.state.update)

    private fun recover(current: UpdateState) {
        val installed = try {
            installedVersionCode()
        } catch (failure: RuntimeException) {
            record.withStateLock {
                if (record.state.update == current) {
                    reportError("读取更新状态失败：${failure.describe()}")
                }
            }
            return
        }

        record.withStateLock {
            if (record.state.update != current) return@withStateLock
            val now = System.currentTimeMillis()
            val settled = settle(current, installed, now)
            if (settled == null) {
                scheduleSettle(current, now)
                return@withStateLock
            }
            try {
                record.persist { it.copy(update = settled) }
            } catch (failure: RuntimeException) {
                reportError("保存更新状态失败：${failure.describe()}")
                return@withStateLock
            }
            settleJob?.cancel()
            settleJob = null
            when (settled.phase) {
                UpdatePhase.COMPLETE ->
                    publish("主侧与当前 App 更新已完成（版本 ${settled.targetVersionCode}）")
                UpdatePhase.FAILED -> publish("更新失败：${settled.detail ?: "更新未生效"}")
                else -> Unit
            }
        }
    }

    /** Schedules a wake-up for the current install while the record lock is held. */
    private fun scheduleSettle(current: UpdateState, now: Long) {
        if (current.phase != UpdatePhase.INSTALLING || current.startedAt <= 0) return
        val remaining = SETTLE_GRACE_MS - (now - current.startedAt)
        settleJob?.cancel()
        settleJob = scope.launch {
            delay(remaining)
            recover(current)
        }
    }

    companion object {
        /** The daemon's install budget for both APKs plus a reply grace period. */
        const val SETTLE_GRACE_MS: Long = SelfUpdate.TOTAL_TIMEOUT_MS + 60_000L

        fun settle(
            current: UpdateState,
            installedVersionCode: Int,
            now: Long,
        ): UpdateState? =
            when (current.phase) {
                UpdatePhase.INSTALLING -> when {
                    current.targetVersionCode > 0 &&
                        installedVersionCode >= current.targetVersionCode ->
                        current.copy(phase = UpdatePhase.COMPLETE, detail = null)
                    current.startedAt > 0 && now - current.startedAt >= SETTLE_GRACE_MS ->
                        current.copy(
                            phase = UpdatePhase.FAILED,
                            detail =
                                "更新超时：已安装版本 $installedVersionCode，" +
                                    "低于更新目标 ${current.targetVersionCode}",
                        )
                    else -> null
                }
                UpdatePhase.INSTALLED -> current.copy(phase = UpdatePhase.COMPLETE)
                UpdatePhase.FAILED -> when {
                    current.targetVersionCode > 0 &&
                        installedVersionCode >= current.targetVersionCode ->
                        current.copy(phase = UpdatePhase.COMPLETE, detail = null)
                    else -> null
                }
                UpdatePhase.IDLE, UpdatePhase.COMPLETE -> null
            }
    }
}
