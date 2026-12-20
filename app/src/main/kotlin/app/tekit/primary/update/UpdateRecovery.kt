package app.tekit.primary.update

import app.tekit.primary.PrimaryState
import app.tekit.primary.apps.md5Hex
import app.tekit.protocol.UpdatePhase
import app.tekit.protocol.describe
import app.tekit.state.UpdateState
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Settles a persisted update from the installed Primary APK or the daemon's success receipt. */
internal class UpdateRecovery(
    private val record: PrimaryState,
    private val scope: CoroutineScope,
    private val installedApk: () -> InstalledApk?,
    private val publish: (String) -> Unit,
    private val reportError: (String) -> Unit,
) {
    data class InstalledApk(val versionCode: Int, val baseApk: File?)

    private var settleJob: Job? = null

    fun recover(): Job? {
        val current = record.state.update
        if (current.phase == UpdatePhase.IDLE || current.phase == UpdatePhase.COMPLETE) return null
        return scope.launch(Dispatchers.IO) { recover(current) }
    }

    private fun recover(current: UpdateState) {
        if (record.state.update != current) return
        val issue = if (current.phase == UpdatePhase.INSTALLED) null else readbackIssue(current)

        record.withStateLock {
            if (record.state.update != current) return@withStateLock
            val settled = if (issue == null) {
                current.copy(phase = UpdatePhase.COMPLETE, detail = null)
            } else {
                if (current.phase != UpdatePhase.INSTALLING || current.startedAt <= 0) {
                    return@withStateLock
                }
                val remaining = SETTLE_GRACE_MS - (System.currentTimeMillis() - current.startedAt)
                if (remaining > 0) {
                    settleJob?.cancel()
                    settleJob = scope.launch(Dispatchers.IO) {
                        delay(remaining)
                        recover(current)
                    }
                    return@withStateLock
                }
                current.copy(phase = UpdatePhase.FAILED, detail = "更新超时：$issue")
            }
            try {
                record.persist { it.copy(update = settled) }
            } catch (failure: RuntimeException) {
                reportError("保存 Tekit 更新状态失败：${failure.describe()}")
                return@withStateLock
            }
            settleJob?.cancel()
            settleJob = null
            val message = when {
                settled.detail != null -> "Tekit ${settled.detail}"
                current.phase == UpdatePhase.INSTALLED -> "Tekit 更新已完成"
                else -> "已确认域内 Tekit 更新完成"
            }
            publish(message)
        }
    }

    /** Returns null when the installed version and, at equality, the base APK confirm an update. */
    private fun readbackIssue(current: UpdateState): String? {
        val target = current.targetVersionCode
        if (target <= 0) return "更新的目标版本无效"
        val installed = try {
            installedApk()
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: RuntimeException) {
            val message = "读取域内 Tekit 的安装信息失败：${failure.describe()}"
            record.withStateLock {
                if (record.state.update == current) reportError(message)
            }
            return message
        } ?: return "无法读取域内 Tekit 的安装信息"

        when {
            installed.versionCode > target -> return null
            installed.versionCode < target ->
                return "域内 Tekit 的已安装版本 ${installed.versionCode} 低于目标版本 $target"
            !APK_MD5.matches(current.targetMd5) -> return "更新记录缺少有效的 APK 校验值"
        }
        val md5 = try {
            installed.baseApk?.let(::md5Hex)
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        } ?: return "无法读取域内 Tekit 版本 $target 的 APK"

        return if (md5.equals(current.targetMd5, ignoreCase = true)) {
            null
        } else {
            "域内 Tekit 版本 $target 的 APK 与更新包不一致"
        }
    }

    companion object {
        /** The daemon's install budget for both APKs plus a reply grace period. */
        const val SETTLE_GRACE_MS: Long = SelfUpdate.TOTAL_TIMEOUT_MS + 60_000L

        private val APK_MD5 = Regex("[0-9a-fA-F]{32}")
    }
}
