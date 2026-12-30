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

    @Test fun preparationFollowsTheTapAndPrecedesTheThreeSeconds() {
        val test = WakeMeasurement(WakeTest(WakeTest.DEFAULT, startedAtElapsedMs = 1_000L))
        assertEquals(SettleStep.SETTLING, test.step(1_239L, 12.0)) // Starts 1 ms before the tap has settled.
        assertEquals(SettleStep.PREPARE, test.step(1_240L, 12.0))
        repeat(WakeMeasurement.PREPARE_FRAMES - 2) { assertEquals(SettleStep.PREPARING, test.step(null, 12.0)) }
        assertEquals(SettleStep.PREPARED, test.step(null, 12.0))
        assertEquals(SettleStep.READY, test.step(null, 12.0))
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

    @Test fun preparingScoresAreDroppedAndTheThreeSecondsStartAfterTheWindowReset() {
        val test = WakeMeasurement(WakeTest(WakeTest.DEFAULT))
        val calls = mutableListOf<String>()
        val prepared = WakeMeasurement.PREPARE_FRAMES
        var completed: WakeTest? = null
        for (frame in 0 until prepared + 75) {
            assertNull(completed)
            completed = stepWakeTestFrame(
                test = test,
                captureEndElapsedMs = 1_000L + frame * 40L,
                rms = 12.0,
                resetDetector = { calls += "cold@$frame:$it" },
                resetWindow = { calls += "window@$frame:$it" },
                onPrepared = { calls += "speak@$frame" },
                // A call heard while preparing must not count; the one at frame 40 must.
                feedAndMeasure = { (frame == 5 || frame == 40) to if (frame == 5) 0.9f else if (frame == 40) 0.25f else 0.04f },
                takePeakScore = { 0.48f },
            )
        }
        assertEquals(listOf("cold@0:0.22", "window@${prepared - 1}:0.22", "speak@${prepared - 1}"), calls)
        assertTrue(completed!!.detected)
        assertEquals(75, completed.means.size)
        assertEquals(0.25f, completed.peakMean, 0f)
        assertEquals(0.48f, completed.peakScore, 0f)
    }

    @Test fun aVoiceThatEndedBeforeThePromptIsNotPartOfTheTest() {
        val prepared = WakeMeasurement.PREPARE_FRAMES
        /** The detector scores 0.3 and fires at [hits]. Returns the result, the window resets and the prompt frame. */
        fun run(hits: Set<Int>, level: (Int) -> Double): Triple<WakeTest, List<Int>, Int> {
            val test = WakeMeasurement(WakeTest(WakeTest.DEFAULT))
            val resets = mutableListOf<Int>()
            var prompt = -1
            var peak = 0f
            for (frame in 0 until prepared + 75) {
                val done = stepWakeTestFrame(
                    test = test,
                    captureEndElapsedMs = 1_000L + frame * 40L,
                    rms = level(frame),
                    resetDetector = {},
                    resetWindow = { resets += frame; peak = 0f },
                    onPrepared = { prompt = frame },
                    feedAndMeasure = {
                        val hit = frame in hits
                        if (hit) peak = 0.6f
                        hit to if (hit) 0.3f else 0f
                    },
                    takePeakScore = { peak },
                )
                if (done != null) return Triple(done, resets, prompt)
            }
            error("The test never finished")
        }
        // "Hey Muse" ended just before the prompt and fires just after it, into a quiet room.
        val early = run(setOf(prepared + 3)) { if (it < prepared) 200.0 else 24.0 }
        assertFalse(early.first.detected)
        assertEquals(0f, early.first.peakMean, 0f)
        assertEquals(0f, early.first.peakScore, 0f)
        assertEquals(75, early.first.means.size)
        assertEquals(prepared - 1, early.third)
        // Said again after the prompt: that one counts, from a clean window.
        val again = run(setOf(prepared + 3, prepared + 40)) { if (it < prepared || it in prepared + 25..prepared + 40) 200.0 else 24.0 }
        assertTrue(again.first.detected)
        assertEquals(1, again.first.means.count { it > 0f })
        assertEquals(listOf(prepared - 1, prepared + 25), again.second)
        // Nothing was said early. An unsteady room neither delays the prompt nor hides the call.
        val normal = run(setOf(prepared + 20)) { if (it >= prepared + 5) 90.0 else if (it % 4 == 0) 60.0 else 20.0 }
        assertTrue(normal.first.detected)
        assertEquals(prepared - 1, normal.third)
        // The click of the button is louder than a distant call, but too short to be a voice.
        val distant = run(setOf(prepared + 20)) { if (it in 2..4) 400.0 else if (it in prepared + 5..prepared + 20) 60.0 else 20.0 }
        assertTrue(distant.first.detected)
        assertEquals(listOf(prepared - 1), distant.second)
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

            // Once the detector is prepared, markWakeTestReady clears settling without replacing WakeTest identity.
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
            // Audio read after the tail but recorded during the sound is still the sound.
            assertTrue(EchoMuseRuntime.shouldMuteCallMicForSound(nowElapsedMs = 1_250L, captureStartElapsedMs = 910L))
            assertFalse(EchoMuseRuntime.shouldMuteCallMicForSound(nowElapsedMs = 1_550L, captureStartElapsedMs = 1_240L))
        } finally {
            EchoMuseRuntime.soundPlayerFactory = originalFactory
            EchoMuseRuntime.attachStoreForTest(null, initialState = EchoMuseUiState())
        }
    }

    @Test fun framesRecordedDuringTheTapNeverReachTheDetectorHoweverLateTheyAreRead() {
        // Click at 1,000 ms. The frame recorded over 940..980 stays out no matter when it is read:
        // the step has no read time to be misled by.
        val test = WakeMeasurement(WakeTest(WakeTest.DEFAULT, startedAtElapsedMs = 1_000L))
        assertEquals(SettleStep.SETTLING, test.step(980L, 12.0))
        assertEquals(SettleStep.SETTLING, test.step(null, 12.0)) // Backlog without a timestamp.
        for (backlogMs in listOf(0L, 20L, 80L, 160L, 200L, 240L, 280L, 320L)) {
            val request = WakeTest(WakeTest.DEFAULT, startedAtElapsedMs = 1_000L)
            val measurement = WakeMeasurement(request)
            val fed = mutableListOf<Long>()
            var completed: WakeTest? = null
            var end = 1_000L - backlogMs
            while (completed == null && end < 1_000L + 8_000L) {
                completed = stepWakeTestFrame(
                    test = measurement,
                    captureEndElapsedMs = end,
                    rms = 12.0,
                    resetDetector = {},
                    resetWindow = {},
                    feedAndMeasure = { fed += end - 40L; false to 0.05f },
                    takePeakScore = { 0.05f },
                )
                end += 40L
            }
            assertNotNull("backlog=$backlogMs", completed)
            assertEquals("backlog=$backlogMs", WakeMeasurement.PREPARE_FRAMES + 75, fed.size)
            assertTrue("backlog=$backlogMs", fed.first() >= 1_200L)
            // Tap, preparation and measurement end well inside the 8 s limit of startWakeTest.
            assertTrue("backlog=$backlogMs", end - 40L <= 1_000L + 4_000L)
        }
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
