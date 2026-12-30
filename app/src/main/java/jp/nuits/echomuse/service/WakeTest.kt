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
    /** Not fed: the frame may contain the tap that started the test. */
    SETTLING,
    /** First clean frame: clear the detector, then feed it. */
    PREPARE,
    /** Room sound that readies the detector; its scores are dropped. */
    PREPARING,
    /** Last preparing frame: the three seconds start with the next one. */
    PREPARED,
    /** Only what was said while preparing can score here: feed it, but count it as silence. */
    LEFTOVER,
    /** First frame that may be a new voice after [LEFTOVER]: clear the scores, then measure. */
    READY_AFTER_LEFTOVER,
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
internal class WakeMeasurement(val request: WakeTest) {
    companion object {
        /** Post-tap settle window to ignore the finger-tap thud on screen. */
        const val TAP_SETTLE_MS = 200L
        /**
         * 600 ms of room sound between the cold reset and "say Hey Muse". A cold detector misses
         * calls that standby hears; without this the test would understate the threshold.
         */
        const val PREPARE_FRAMES = 15
        /**
         * The detector remembers a voice for over a second. After the prompt, until something is
         * at least this loud compared with the preparation, a score can only come from a voice
         * that was already over, so it is not part of the test.
         */
        const val VOICE_RATIO = 0.5
        /** A voice lasts at least this many preparing frames; the click of the button does not. */
        const val VOICE_FRAMES = 4
        const val FRAME_MS = RealtimeVoiceCall.FRAME_MS
    }

    private val means = mutableListOf<Float>()
    private var detected = false
    private var preparedFrames = 0
    private val prepareRms = mutableListOf<Double>()
    private var leftover = false
    private var voiceMayHaveStarted = false

    /**
     * [captureEndElapsedMs] is when the frame was recorded, not when it was read, so a late
     * reader cannot mistake the tap for new audio. Null (unknown) keeps settling.
     * [rms] is the frame's level before automatic gain.
     */
    fun step(captureEndElapsedMs: Long?, rms: Double, frameDurationMs: Long = FRAME_MS): SettleStep {
        if (preparedFrames == 0 && (captureEndElapsedMs == null ||
                captureEndElapsedMs - frameDurationMs < request.startedAtElapsedMs + TAP_SETTLE_MS)
        ) return SettleStep.SETTLING
        if (preparedFrames == PREPARE_FRAMES) {
            if (voiceMayHaveStarted) return SettleStep.READY
            voiceMayHaveStarted = rms >= prepareRms.sortedDescending()[VOICE_FRAMES - 1] * VOICE_RATIO
            val hadLeftover = leftover
            leftover = !voiceMayHaveStarted
            return when {
                leftover -> SettleStep.LEFTOVER
                hadLeftover -> SettleStep.READY_AFTER_LEFTOVER
                else -> SettleStep.READY
            }
        }
        prepareRms += rms
        return when (++preparedFrames) {
            1 -> SettleStep.PREPARE
            PREPARE_FRAMES -> SettleStep.PREPARED
            else -> SettleStep.PREPARING
        }
    }

    fun append(mean: Float, woke: Boolean): Boolean {
        means.add(mean)
        detected = detected || woke
        return means.size * RealtimeVoiceCall.FRAME_SAMPLES >= 3 * RealtimeVoiceCall.SAMPLE_RATE
    }

    fun result(peakScore: Float) = request.copy(
        running = false, detected = detected, peakScore = if (leftover) 0f else peakScore,
        peakMean = means.max(), means = means.toList(),
    )
}

internal fun EchoMuseUiState.markWakeTestReady(request: WakeTest): EchoMuseUiState =
    if (wakeTuning && wakeTest === request) copy(wakeTestSettling = false) else this

internal fun EchoMuseUiState.finishWakeTest(request: WakeTest, result: WakeTest): EchoMuseUiState =
    if (wakeTuning && wakeTest === request) {
        copy(wakeTest = result, wakeTestSettling = false, wakeTestInputHeld = false)
    } else this
