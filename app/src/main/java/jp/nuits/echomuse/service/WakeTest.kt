package jp.nuits.echomuse.service

import jp.nuits.muse.protocol.RealtimeVoiceCall

/** Thresholds use hundredths so that repeated +/- taps never drift. */
data class WakeTest(
    val threshold: Int,
    val running: Boolean = true,
    val detected: Boolean = false,
    val peakScore: Float = 0f,
    val peakMean: Float = 0f,
    val means: List<Float> = emptyList(),
    val failed: Boolean = false,
    val startedAtElapsedMs: Long = 0L,
) {
    companion object {
        const val LOW = 26
        const val DEFAULT = 22
        const val HIGH = 13
        const val MIN_THRESHOLD = 10
        const val MAX_THRESHOLD = 50
    }
}

internal enum class SettleStep {
    SETTLING,
    SETTLED_NOW,
    READY_NOW,
    READY,
}

internal enum class WakeTestTouchOutcome {
    PASS_THROUGH,
    CONSUME_CANCEL,
}

internal fun handleWakeTestButtonTouch(
    actionMasked: Int,
    isEnabled: Boolean,
    isPressed: Boolean,
    x: Float,
    y: Float,
    width: Int,
    height: Int,
    setInputHold: (Boolean) -> Unit,
    clearPressed: () -> Unit,
    scheduleReleaseHold: () -> Unit,
): WakeTestTouchOutcome = when (actionMasked) {
    0 -> { // MotionEvent.ACTION_DOWN
        if (isEnabled) setInputHold(true)
        WakeTestTouchOutcome.PASS_THROUGH
    }
    3 -> { // MotionEvent.ACTION_CANCEL
        setInputHold(false)
        WakeTestTouchOutcome.PASS_THROUGH
    }
    1 -> { // MotionEvent.ACTION_UP
        val inside = isEnabled && isPressed &&
            width > 0 && height > 0 &&
            x >= 0f && x < width.toFloat() &&
            y >= 0f && y < height.toFloat()
        if (!inside) {
            setInputHold(false)
            clearPressed()
            WakeTestTouchOutcome.CONSUME_CANCEL
        } else {
            scheduleReleaseHold()
            WakeTestTouchOutcome.PASS_THROUGH
        }
    }
    else -> WakeTestTouchOutcome.PASS_THROUGH
}

/** Audio-thread only. Keep one maximum per 40 ms frame, never the microphone PCM. */
internal class WakeMeasurement(
    val request: WakeTest,
    private var settleFramesRemaining: Int = 0,
) {
    companion object {
        /** 5 * 40 ms = 200 ms post-tap settle window to ignore the finger-tap thud on screen. */
        const val TAP_SETTLE_FRAMES = 5
        const val TAP_SETTLE_MS = 200L
        const val FRAME_MS = RealtimeVoiceCall.FRAME_MS
    }

    private val means = mutableListOf<Float>()
    private var detected = false
    private var settled = settleFramesRemaining <= 0 && request.startedAtElapsedMs <= 0L

    fun stepSettle(): SettleStep {
        if (settled) return SettleStep.READY
        if (settleFramesRemaining <= 0) {
            settled = true
            return SettleStep.READY
        }
        settleFramesRemaining -= 1
        return if (settleFramesRemaining == 0) {
            settled = true
            SettleStep.SETTLED_NOW
        } else {
            SettleStep.SETTLING
        }
    }

    fun stepSettleAt(
        readElapsedMs: Long,
        captureLatencyMs: Long,
        frameDurationMs: Long = FRAME_MS,
        fromBacklog: Boolean = false,
    ): SettleStep {
        if (settled) return SettleStep.READY
        val startedAt = request.startedAtElapsedMs
        if (startedAt <= 0L) return stepSettle()
        if (fromBacklog) return SettleStep.SETTLING
        val latency = captureLatencyMs.coerceIn(0L, RealtimeVoiceCall.MAX_DEVICE_LATENCY_MS)
        val frameEndMs = readElapsedMs - latency
        val frameStartMs = frameEndMs - frameDurationMs
        val settleUntilMs = startedAt + TAP_SETTLE_MS
        return when {
            frameStartMs >= settleUntilMs -> {
                settled = true
                SettleStep.READY_NOW
            }
            frameEndMs >= settleUntilMs -> {
                settled = true
                SettleStep.SETTLED_NOW
            }
            else -> SettleStep.SETTLING
        }
    }

    fun append(mean: Float, woke: Boolean): Boolean {
        means.add(mean)
        detected = detected || woke
        return means.size * RealtimeVoiceCall.FRAME_SAMPLES >= 3 * RealtimeVoiceCall.SAMPLE_RATE
    }

    fun result(peakScore: Float) = request.copy(
        running = false, detected = detected, peakScore = peakScore,
        peakMean = means.max(), means = means.toList(),
    )
}

internal fun EchoMuseUiState.markWakeTestReady(request: WakeTest): EchoMuseUiState =
    if (wakeTuning && wakeTest === request) copy(wakeTestSettling = false) else this

internal fun EchoMuseUiState.finishWakeTest(request: WakeTest, result: WakeTest): EchoMuseUiState =
    if (wakeTuning && wakeTest === request) {
        copy(wakeTest = result, wakeTestSettling = false, wakeTestInputHeld = false)
    } else this
