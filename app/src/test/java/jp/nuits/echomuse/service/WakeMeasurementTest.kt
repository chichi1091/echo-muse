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
                resetDetector = { resets += it },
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

    @Test fun captureLatencyAwareSettleExcludesDelayedPreClickTapFramesAcrossBacklogs() {
        // Click confirmed at t = 1_000 ms; finger touched screen at t = 945 ms (-55 ms).
        // Across backlogs 0..320 ms, no frame whose capture interval starts before 1_200 ms (+200 ms) enters measurement.
        val clickMs = 1_000L
        val pressMs = clickMs - 55L
        val settleDeadlineMs = clickMs + WakeMeasurement.TAP_SETTLE_MS
        for (backlogMs in listOf(0L, 20L, 80L, 160L, 200L, 240L, 280L, 320L)) {
            val req = WakeTest(WakeTest.DEFAULT, startedAtElapsedMs = clickMs)
            val test = WakeMeasurement(req, WakeMeasurement.TAP_SETTLE_FRAMES)
            val measuredCaptureStarts = mutableListOf<Long>()
            val resets = mutableListOf<Float>()
            var settledCount = 0
            var completed: WakeTest? = null

            // Simulate buffered frames draining rapidly after the click, then live 40 ms frames.
            val bufferedFrames = ((backlogMs + 39L) / 40L).toInt()
            for (i in 0 until bufferedFrames + 95) {
                val isBuffered = i < bufferedFrames
                val readElapsedMs: Long
                val latencyMs: Long
                if (isBuffered) {
                    val remainingLag = (backlogMs - i * 40L).coerceAtLeast(0L)
                    readElapsedMs = clickMs + 1L + i
                    latencyMs = remainingLag
                } else {
                    val liveIdx = i - bufferedFrames + 1
                    readElapsedMs = clickMs + liveIdx * 40L
                    latencyMs = 0L
                }
                val frameEndMs = readElapsedMs - latencyMs
                val frameStartMs = frameEndMs - 40L
                val result = stepWakeTestFrame(
                    test = test,
                    resetDetector = { resets += it },
                    onSettled = { settledCount++ },
                    feedAndMeasure = {
                        measuredCaptureStarts += frameStartMs
                        false to 0.05f
                    },
                    takePeakScore = { 0.05f },
                    readElapsedMs = readElapsedMs,
                    captureLatencyMs = latencyMs,
                    frameDurationMs = 40L,
                )
                if (result != null) {
                    completed = result
                    break
                }
            }
            assertNotNull("backlog=$backlogMs must complete 3s measurement", completed)
            assertEquals("backlog=$backlogMs must collect 75 frames", 75, measuredCaptureStarts.size)
            assertEquals("backlog=$backlogMs must reset once at settle", listOf(0.22f), resets)
            assertEquals("backlog=$backlogMs must fire onSettled once", 1, settledCount)
            assertTrue(
                "backlog=$backlogMs first measured start=${measuredCaptureStarts.first()} must be >= $settleDeadlineMs (press=$pressMs)",
                measuredCaptureStarts.first() >= settleDeadlineMs,
            )
            assertTrue(
                "backlog=$backlogMs must never include press time $pressMs",
                measuredCaptureStarts.all { it > pressMs },
            )
        }

        // When AudioTimestamp is unavailable (latency=0) during a fast kernel-buffer burst (fromBacklog=true),
        // settling holds until a real-time blocking read arrives past the settle deadline.
        val burstReq = WakeTest(WakeTest.DEFAULT, startedAtElapsedMs = clickMs)
        val burstTest = WakeMeasurement(burstReq, WakeMeasurement.TAP_SETTLE_FRAMES)
        assertEquals(SettleStep.SETTLING, burstTest.stepSettleAt(clickMs + 250L, 0L, 40L, fromBacklog = true))
        assertEquals(SettleStep.READY_NOW, burstTest.stepSettleAt(clickMs + 290L, 0L, 40L, fromBacklog = false))
    }

    @Test fun wakeTestButtonTouchCancelsOutsideReleaseWithinTouchSlopWithoutBreakingNormalClicks() {
        var held = false
        var pressed = true
        var scheduledRelease = 0

        // 1. Touch down inside enabled button holds detector input.
        assertEquals(
            WakeTestTouchOutcome.PASS_THROUGH,
            handleWakeTestButtonTouch(
                actionMasked = 0, isEnabled = true, isPressed = false, x = 20f, y = 20f, width = 100, height = 50,
                setInputHold = { held = it }, clearPressed = { pressed = false }, scheduleReleaseHold = { scheduledRelease++ },
            ),
        )
        assertTrue(held)

        // 2. Release 1 px outside left edge while View.isPressed is still true (inside Android touchSlop):
        // must release hold, clear pressed, and CONSUME the event so Android does not fire performClick().
        pressed = true
        assertEquals(
            WakeTestTouchOutcome.CONSUME_CANCEL,
            handleWakeTestButtonTouch(
                actionMasked = 1, isEnabled = true, isPressed = true, x = -1f, y = 20f, width = 100, height = 50,
                setInputHold = { held = it }, clearPressed = { pressed = false }, scheduleReleaseHold = { scheduledRelease++ },
            ),
        )
        assertFalse(held)
        assertFalse(pressed)
        assertEquals(0, scheduledRelease)

        // 3. Release far outside bounds -> also consumes and releases hold.
        held = true; pressed = false
        assertEquals(
            WakeTestTouchOutcome.CONSUME_CANCEL,
            handleWakeTestButtonTouch(
                actionMasked = 1, isEnabled = true, isPressed = false, x = -120f, y = 200f, width = 100, height = 50,
                setInputHold = { held = it }, clearPressed = { pressed = false }, scheduleReleaseHold = { scheduledRelease++ },
            ),
        )
        assertFalse(held)

        // 4. ACTION_CANCEL -> releases hold and passes through to View.
        held = true
        assertEquals(
            WakeTestTouchOutcome.PASS_THROUGH,
            handleWakeTestButtonTouch(
                actionMasked = 3, isEnabled = true, isPressed = true, x = 10f, y = 10f, width = 100, height = 50,
                setInputHold = { held = it }, clearPressed = { pressed = false }, scheduleReleaseHold = { scheduledRelease++ },
            ),
        )
        assertFalse(held)

        // 5. Normal release inside bounds -> passes through so OnClickListener runs, scheduling hold release.
        held = true; pressed = true
        assertEquals(
            WakeTestTouchOutcome.PASS_THROUGH,
            handleWakeTestButtonTouch(
                actionMasked = 1, isEnabled = true, isPressed = true, x = 50f, y = 25f, width = 100, height = 50,
                setInputHold = { held = it }, clearPressed = { pressed = false }, scheduleReleaseHold = { scheduledRelease++ },
            ),
        )
        assertTrue(held)
        assertTrue(pressed)
        assertEquals(1, scheduledRelease)
    }
}
