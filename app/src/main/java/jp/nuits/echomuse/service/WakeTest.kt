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
    READY,
}

/** Audio-thread only. Keep one maximum per 40 ms frame, never the microphone PCM. */
internal class WakeMeasurement(
    val request: WakeTest,
    private var settleFramesRemaining: Int = 0,
) {
    companion object {
        /** 5 * 40 ms = 200 ms post-tap settle window to ignore the finger-tap thud on screen. */
        const val TAP_SETTLE_FRAMES = 5
    }

    private val means = mutableListOf<Float>()
    private var detected = false

    fun stepSettle(): SettleStep {
        if (settleFramesRemaining <= 0) return SettleStep.READY
        settleFramesRemaining -= 1
        return if (settleFramesRemaining == 0) SettleStep.SETTLED_NOW else SettleStep.SETTLING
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
