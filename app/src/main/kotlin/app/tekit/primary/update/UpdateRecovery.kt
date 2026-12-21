package app.tekit.primary.update

import app.tekit.primary.PrimaryState
import app.tekit.primary.apps.md5Hex
import app.tekit.protocol.describe
import app.tekit.state.UpdatePhase
import app.tekit.state.UpdateState
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/** Settles a persisted update from the running build and the installed Primary APK. */
internal class UpdateRecovery(
    private val record: PrimaryState,
    private val scope: CoroutineScope,
    private val runningProductVersion: String,
    private val installedApk: () -> InstalledApk?,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val reportError: (String) -> Unit,
) {
    data class InstalledApk(val versionCode: Long, val baseApk: File?)

    private var followUp: Pair<UpdateState, Job>? = null

    fun recover(): Job? {
        val current = record.state.update
        if (current.phase == UpdatePhase.IDLE || current.phase == UpdatePhase.COMPLETE) return null
        return scope.launch(io) { recover(current) }
    }

    private fun recover(current: UpdateState, deadlineReached: Boolean = false, retryingSave: Boolean = false) {
        if (record.state.update != current) return
        val issue = readbackIssue(current)

        record.withStateLock {
            if (record.state.update != current) return@withStateLock
            val remaining = if (current.startedAt > 0) {
                SETTLE_GRACE_MS - (System.currentTimeMillis() - current.startedAt).coerceAtLeast(0)
            } else {
                0L
            }
            // Once scheduled, the grace period elapses independently of wall clock changes.
            val expired = deadlineReached || remaining <= 0
            val settled = if (issue == null) {
                current.copy(phase = UpdatePhase.COMPLETE, detail = null)
            } else {
                if (!current.awaitingConfirmation) return@withStateLock
                if (!expired) {
                    if (followUp?.first != current) schedule(current, remaining, deadlineReached = true)
                    return@withStateLock
                }
                val detail = if (current.startedAt > 0) "更新超时：$issue" else "更新记录缺少有效的开始时间：$issue"
                current.copy(phase = UpdatePhase.FAILED, detail = detail)
            }
            try {
                record.persist { it.copy(update = settled) }
            } catch (failure: RuntimeException) {
                reportError("保存 Tekit 更新状态失败：${failure.describe()}")
                if (current.awaitingConfirmation && !retryingSave && failure.cause is IOException) {
                    schedule(current, SAVE_RETRY_MS, deadlineReached = expired, retryingSave = true)
                }
                return@withStateLock
            }
            followUp?.second?.cancel()
            followUp = null
        }
    }

    /** Called with the record lock held. A timer checks the target again after its delay. */
    private fun schedule(current: UpdateState, waitMs: Long, deadlineReached: Boolean, retryingSave: Boolean = false) {
        followUp?.second?.cancel()
        followUp = current to scope.launch(io) {
            delay(waitMs)
            val job = coroutineContext.job
            val latest = record.withStateLock {
                if (followUp?.second !== job) return@withStateLock false
                followUp = null
                true
            }
            if (latest) recover(current, deadlineReached, retryingSave)
        }
    }

    /** Requires exact matches for the running product version, Android version code and APK digest. */
    private fun readbackIssue(current: UpdateState): String? {
        val targetProductVersion = current.targetProductVersion
        val targetVersionCode = current.targetVersionCode
        if (!SelfUpdatePolicy.isValidProductVersion(targetProductVersion)) {
            return "更新记录缺少有效的 Tekit 目标产品版本"
        }
        if (targetVersionCode <= 0) return "更新记录缺少有效的目标 Android 版本代码"
        if (!APK_MD5.matches(current.targetMd5)) return "更新记录缺少有效的 APK 校验值"
        if (runningProductVersion != targetProductVersion) {
            return "域内 Tekit 当前运行的产品版本 $runningProductVersion 与目标产品版本 $targetProductVersion 不一致"
        }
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

        if (installed.versionCode != targetVersionCode.toLong()) {
            return "域内 Tekit 的已安装 Android 版本代码 ${installed.versionCode} 与目标 $targetVersionCode 不一致"
        }
        val md5 = try {
            installed.baseApk?.let(::md5Hex)
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        } ?: return "无法读取域内 Tekit 产品版本 $targetProductVersion 的 APK"

        return if (md5.equals(current.targetMd5, ignoreCase = true)) {
            null
        } else {
            "域内 Tekit 产品版本 $targetProductVersion 的 APK 与更新包不一致"
        }
    }

    companion object {
        /** The daemon's install budget plus time for the reply and installed APK readback. */
        const val SETTLE_GRACE_MS: Long = SelfUpdate.DEFAULT_TIMEOUT_MS + 60_000L

        private const val SAVE_RETRY_MS = 5_000L
        private val APK_MD5 = Regex("[0-9a-fA-F]{32}")
    }
}
