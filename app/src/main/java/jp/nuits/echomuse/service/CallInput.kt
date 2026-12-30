package jp.nuits.echomuse.service

import jp.nuits.muse.protocol.RealtimeVoiceCall
import jp.nuits.muse.protocol.VoicePcmSource
import jp.nuits.muse.wakeword.PreRollFrameBuffer
import kotlinx.coroutines.delay

internal class CallInput(
    private val buffer: PreRollFrameBuffer,
    private val muteInput: () -> Boolean = { false },
    private val deviceLatencyMs: () -> Long = { 0L },
    private val gainScale: () -> Double = { 1.0 },
    private val active: () -> Boolean,
) : VoicePcmSource {
    override val realtime = true
    // Both entry points rely on CallSilenceTimer. The independent wake guard can reject quiet speech.
    override val wakePreRollBytes: Int? get() = null
    override val inputLatencyMs: Long
        get() = (deviceLatencyMs().coerceAtLeast(0L) +
            buffer.backlogBytes().toLong() * 1000L / (RealtimeVoiceCall.SAMPLE_RATE * 2L))
            .coerceAtMost(RealtimeVoiceCall.MAX_DEVICE_LATENCY_MS)
    override val autoGainScale: Double
        get() = gainScale().let { if (it.isFinite() && it > 1.0) it else 1.0 }
    override fun backlogBytes() = buffer.backlogBytes()

    override suspend fun nextFrame(): ByteArray? {
        while (active()) {
            buffer.pollTriggeredFrame()?.let { frame ->
                return if (muteInput()) ByteArray(frame.size) else frame
            }
            delay(10L)
        }
        return null
    }
}
