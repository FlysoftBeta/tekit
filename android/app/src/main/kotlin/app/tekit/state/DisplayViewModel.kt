package app.tekit.state

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.tekit.R
import app.tekit.protocol.DisplayDensityParams
import app.tekit.protocol.DisplayTrial
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The scale as Windows shows it: the density as a percentage of the baseline, so a larger scale
 * draws everything larger and leaves a smaller width.
 */
internal object DisplayScale {
    const val MIN_PERCENT = 70
    const val MAX_PERCENT = 150
    const val STEP_PERCENT = 5

    fun density(baseline: Int, percent: Int): Int = (baseline * percent / 100f).roundToInt()

    fun percent(baseline: Int, density: Int): Int = (density * 100f / baseline).roundToInt()

    /** The slider position for [value], which need not lie on a step. */
    fun snap(value: Float): Int = ((value / STEP_PERCENT).roundToInt() * STEP_PERCENT)
        .coerceIn(MIN_PERCENT, MAX_PERCENT)
}

internal data class DisplayUiState(
    val changing: Boolean = false,
    /** Seconds until teksystemd undoes the density on trial; null without a trial. */
    val secondsLeft: Int? = null,
    val action: ActionState = ActionState.Idle,
)

/**
 * Puts a display density on trial and keeps or undoes it. teksystemd owns the trial and its
 * timeout; the countdown here only mirrors it. The view model outlives the activity recreation
 * that a density change causes.
 */
internal class DisplayViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application
    private val mutableState = MutableStateFlow(DisplayUiState())
    val state: StateFlow<DisplayUiState> = mutableState.asStateFlow()
    private var countdown: Job? = null

    fun attempt(density: Int) {
        if (mutableState.value.changing || mutableState.value.secondsLeft != null) return
        mutableState.value = DisplayUiState(changing = true)
        viewModelScope.launch {
            try {
                SystemdConnection.call(Methods.SystemdDisplayTry, DisplayDensityParams(density))
            } catch (failure: RpcException) {
                mutableState.value = DisplayUiState(action = ActionState.Failed(failure.toError()))
                return@launch
            }
            startCountdown()
        }
    }

    fun confirm() {
        countdown?.cancel()
        mutableState.update { it.copy(secondsLeft = null, changing = true) }
        viewModelScope.launch {
            val action = try {
                SystemdConnection.call(Methods.SystemdDisplayConfirm, Unit)
                ActionState.Idle
            } catch (failure: RpcException) {
                if (failure.code == ErrorCode.NOT_FOUND) {
                    ActionState.Failed(
                        RpcException(ErrorCode.NOT_FOUND, app.getString(R.string.display_expired), failure).toError(),
                    )
                } else {
                    ActionState.Failed(failure.toError())
                }
            }
            mutableState.value = DisplayUiState(action = action)
        }
    }

    fun cancel() {
        countdown?.cancel()
        mutableState.update { it.copy(secondsLeft = null, changing = true) }
        viewModelScope.launch {
            val action = try {
                SystemdConnection.call(Methods.SystemdDisplayCancel, Unit)
                ActionState.Idle
            } catch (failure: RpcException) {
                ActionState.Failed(failure.toError())
            }
            mutableState.value = DisplayUiState(action = action)
        }
    }

    private fun startCountdown() {
        countdown = viewModelScope.launch {
            for (seconds in (DisplayTrial.TIMEOUT_MS / 1000).toInt() downTo 1) {
                mutableState.value = DisplayUiState(secondsLeft = seconds)
                delay(1_000)
            }
            mutableState.value = DisplayUiState()
        }
    }
}
