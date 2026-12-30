package jp.nuits.echomuse.service

import org.junit.Assert.*
import org.junit.Test

class WakeMeasurementTest {
    @Test fun threeSecondsIncludeTheTriggerFrameAndKeepRawAndMeanPeaksSeparate() {
        val test = WakeMeasurement(WakeTest(10))
        repeat(74) { assertFalse(test.append(if (it == 8) 0.11f else 0f, it == 8)) }
        assertTrue(test.append(0.01f, false))
        val result = test.result(0.266f)
        assertFalse(result.running)
        assertTrue(result.detected)
        assertEquals(0.11f, result.peakMean, 0f)
        assertEquals(0.266f, result.peakScore, 0f)
        assertEquals(75, result.means.size)
    }

    @Test fun belowThresholdMeasurementsSurviveAndStaleCompletionsAreIgnored() {
        val request = WakeTest(WakeTest.HIGH)
        val test = WakeMeasurement(request)
        repeat(75) { test.append(0.11f, false) }
        val miss = test.result(0.266f)
        val state = EchoMuseUiState(wakeTuning = true, wakeTest = request)
        val done = state.finishWakeTest(request, miss)
        assertFalse(miss.detected)
        assertEquals(0.11f, done.wakeTest!!.peakMean, 0f)
        assertSame(done, done.finishWakeTest(request, request.copy(failed = true)))
        val retry = state.copy(wakeTest = request.copy())
        assertSame(retry, retry.finishWakeTest(request, miss))
        val closed = state.copy(wakeTuning = false, wakeTest = null)
        assertSame(closed, closed.finishWakeTest(request, miss))
    }

    @Test fun leavingTuningOnlyCommitsAnExplicitSave() {
        val ready = EchoMuseUiState(isPaired = true, hasSdkToken = true)
        EchoMuseRuntime.attachStoreForTest(null, initialState = ready)
        try {
            assertTrue(EchoMuseRuntime.beginWakeTuning())
            EchoMuseRuntime.startWakeTest(10)
            assertTrue(EchoMuseRuntime.state.value.wakeTest!!.running)
            EchoMuseRuntime.endWakeTuning()
            assertEquals(ready, EchoMuseRuntime.state.value)
            assertTrue(EchoMuseRuntime.beginWakeTuning())
            EchoMuseRuntime.endWakeTuning(11)
            assertEquals(ready.copy(wakeThreshold = 11), EchoMuseRuntime.state.value)
            EchoMuseRuntime.setWakeWordEnabled(false)
            assertFalse(EchoMuseRuntime.beginWakeTuning())
        } finally {
            EchoMuseRuntime.attachStoreForTest(null, initialState = EchoMuseUiState())
        }
    }

    @Test fun tapSettleWindowSkipsInitialFramesAndClearsBeforeThreeSecondMeasurement() {
        val test = WakeMeasurement(WakeTest(WakeTest.DEFAULT), WakeMeasurement.TAP_SETTLE_FRAMES)
        repeat(WakeMeasurement.TAP_SETTLE_FRAMES - 1) {
            assertEquals(SettleStep.SETTLING, test.stepSettle())
        }
        assertEquals(SettleStep.SETTLED_NOW, test.stepSettle())
        repeat(74) {
            assertEquals(SettleStep.READY, test.stepSettle())
            assertFalse(test.append(0.05f, false))
        }
        assertEquals(SettleStep.READY, test.stepSettle())
        assertTrue(test.append(0.24f, true))
        val result = test.result(0.41f)
        assertTrue(result.detected)
        assertEquals(75, result.means.size)
        assertEquals(0.24f, result.peakMean, 0f)
        assertEquals(0.41f, result.peakScore, 0f)
    }

    @Test fun thresholdRangeSupportsUpToPointFiveZeroAndClampsOutOfRangeInputs() {
        assertEquals(50, WakeTest.MAX_THRESHOLD)
        val ready = EchoMuseUiState(isPaired = true, hasSdkToken = true)
        EchoMuseRuntime.attachStoreForTest(null, initialState = ready)
        try {
            assertTrue(EchoMuseRuntime.beginWakeTuning())
            EchoMuseRuntime.startWakeTest(50)
            assertEquals(50, EchoMuseRuntime.state.value.wakeTest!!.threshold)
            EchoMuseRuntime.endWakeTuning(50)
            assertEquals(50, EchoMuseRuntime.state.value.wakeThreshold)

            assertTrue(EchoMuseRuntime.beginWakeTuning())
            EchoMuseRuntime.endWakeTuning(99)
            assertEquals(WakeTest.MAX_THRESHOLD, EchoMuseRuntime.state.value.wakeThreshold)

            assertTrue(EchoMuseRuntime.beginWakeTuning())
            EchoMuseRuntime.endWakeTuning(1)
            assertEquals(WakeTest.MIN_THRESHOLD, EchoMuseRuntime.state.value.wakeThreshold)
        } finally {
            EchoMuseRuntime.attachStoreForTest(null, initialState = EchoMuseUiState())
        }
    }

    @Test fun tapSettleDoesNotFeedDetectorUntilSettledAndResetsWindowBefore75Frames() {
        val test = WakeMeasurement(WakeTest(WakeTest.DEFAULT), WakeMeasurement.TAP_SETTLE_FRAMES)
        val fedFrames = mutableListOf<Int>()
        val resets = mutableListOf<Float>()
        var settledAt = -1
        var completed: WakeTest? = null
        for (frame in 0 until 80) {
            val result = stepWakeTestFrame(
                test = test,
                resetWindow = { resets += it },
                onSettled = { settledAt = frame },
                feedAndMeasure = {
                    fedFrames += frame
                    (frame == 40) to if (frame == 40) 0.25f else 0.04f
                },
                takePeakScore = { 0.48f },
            )
            if (frame < 79) {
                assertNull(result)
            } else {
                completed = result
            }
        }
        // Frames 0..4 (200 ms tap-thud settle window) never feed the wake-word detector.
        assertEquals(4, settledAt)
        assertEquals((5 until 80).toList(), fedFrames)
        assertEquals(listOf(0.22f), resets)
        assertNotNull(completed)
        assertTrue(completed!!.detected)
        assertEquals(75, completed.means.size)
        assertEquals(0.25f, completed.peakMean, 0f)
        assertEquals(0.48f, completed.peakScore, 0f)
    }

    @Test fun touchDownHoldPausesDetectorWithoutColdResetAndReleasesOnCancelOrTestStart() {
        // Normal standby / tuning idle feeds detector; touch-down hold pauses feeding during tuning idle only.
        assertTrue(shouldFeedWakeDetector(willFeed = true, wakeTuning = false, hasRunningTest = false, wakeTestInputHeld = true))
        assertTrue(shouldFeedWakeDetector(willFeed = true, wakeTuning = true, hasRunningTest = false, wakeTestInputHeld = false))
        assertFalse(shouldFeedWakeDetector(willFeed = true, wakeTuning = true, hasRunningTest = false, wakeTestInputHeld = true))
        assertTrue(shouldFeedWakeDetector(willFeed = true, wakeTuning = true, hasRunningTest = true, wakeTestInputHeld = true))
        assertFalse(shouldFeedWakeDetector(willFeed = false, wakeTuning = true, hasRunningTest = false, wakeTestInputHeld = false))

        val ready = EchoMuseUiState(isPaired = true, hasSdkToken = true)
        EchoMuseRuntime.attachStoreForTest(null, initialState = ready)
        try {
            // Outside tuning, hold is ignored.
            EchoMuseRuntime.setWakeTestInputHold(true)
            assertFalse(EchoMuseRuntime.state.value.wakeTestInputHeld)

            assertTrue(EchoMuseRuntime.beginWakeTuning())
            EchoMuseRuntime.setWakeTestInputHold(true)
            assertTrue(EchoMuseRuntime.state.value.wakeTestInputHeld)
            assertFalse(EchoMuseRuntime.state.value.wakeTestSettling)

            // Cancelling the press returns cleanly to normal warm tuning.
            EchoMuseRuntime.setWakeTestInputHold(false)
            assertFalse(EchoMuseRuntime.state.value.wakeTestInputHeld)

            // Pressing then clicking transitions atomically from hold -> settling=true.
            EchoMuseRuntime.setWakeTestInputHold(true)
            assertTrue(EchoMuseRuntime.state.value.wakeTestInputHeld)
            EchoMuseRuntime.startWakeTest(WakeTest.DEFAULT)
            val started = EchoMuseRuntime.state.value
            val req = requireNotNull(started.wakeTest)
            assertTrue(req.running)
            assertFalse(started.wakeTestInputHeld)
            assertTrue(started.wakeTestSettling)

            // Once 200 ms settle completes, markWakeTestReady clears settling without replacing WakeTest identity.
            val readyToSpeak = started.markWakeTestReady(req)
            assertSame(req, readyToSpeak.wakeTest)
            assertFalse(readyToSpeak.wakeTestSettling)
            // Stale requests are ignored.
            assertSame(started, started.markWakeTestReady(req.copy()))
        } finally {
            EchoMuseRuntime.attachStoreForTest(null, initialState = EchoMuseUiState())
        }
    }

    @Test fun shortSoundEffectAndInterruptionHoldEchoSuppressionThrough220msTail() {
        val originalFactory = EchoMuseRuntime.soundPlayerFactory
        EchoMuseRuntime.attachStoreForTest(null, initialState = EchoMuseUiState())
        try {
            val guard = jp.nuits.muse.audio.PlaybackEchoGuard(220L)
            var currentState = jp.nuits.muse.audio.SoundPlayer.State.IDLE
            val player = object : jp.nuits.muse.audio.SoundPlayer {
                override val state get() = currentState
                override val interruptions = 0L
                override suspend fun play(mp3: ByteArray, limitMs: Int, beforeStart: () -> Unit): Int {
                    beforeStart()
                    guard.isActive(busy = true, nowElapsedMs = 5L)
                    guard.isActive(busy = true, nowElapsedMs = 35L)
                    return 30
                }
                override fun isPlayingOrInEchoTail(nowElapsedMs: Long): Boolean =
                    guard.isActive(busy = currentState == jp.nuits.muse.audio.SoundPlayer.State.BUSY, nowElapsedMs = nowElapsedMs)
            }
            EchoMuseRuntime.soundPlayerFactory = { player }

            // Short 30 ms sound [5 ms, 35 ms] completes between 0 ms and 40 ms mic reads.
            kotlinx.coroutines.runBlocking {
                EchoMuseRuntime.runtimeSoundPlayer.play(ByteArray(4), 30_000) {}
            }
            assertEquals(jp.nuits.muse.audio.SoundPlayer.State.IDLE, player.state)
            assertTrue(EchoMuseRuntime.runtimeSoundPlayer.isPlayingOrInEchoTail(40L))
            assertTrue(EchoMuseRuntime.shouldMuteCallMicForSound(nowElapsedMs = 40L))
            assertTrue(EchoMuseRuntime.shouldMuteCallMicForSound(nowElapsedMs = 240L))
            assertFalse(EchoMuseRuntime.shouldMuteCallMicForSound(nowElapsedMs = 255L))

            // Closing an actively playing sound preserves the 220 ms room echo tail.
            currentState = jp.nuits.muse.audio.SoundPlayer.State.BUSY
            assertTrue(EchoMuseRuntime.shouldMuteCallMicForSound(nowElapsedMs = 1_000L))
            EchoMuseRuntime.closeSoundPlayer(nowElapsedMs = 1_020L)
            currentState = jp.nuits.muse.audio.SoundPlayer.State.IDLE
            assertTrue(EchoMuseRuntime.shouldMuteCallMicForSound(nowElapsedMs = 1_239L))
            assertFalse(EchoMuseRuntime.shouldMuteCallMicForSound(nowElapsedMs = 1_240L))
        } finally {
            EchoMuseRuntime.soundPlayerFactory = originalFactory
            EchoMuseRuntime.attachStoreForTest(null, initialState = EchoMuseUiState())
        }
    }
}
