package jp.nuits.echomuse.service

import org.junit.Assert.*
import org.junit.Test

class AutoNightDimTest {
    private fun dim() = EchoMuseRuntime.state.value.nightDimEnabled
    private fun resetToDay() { if (dim()) EchoMuseRuntime.toggleNightDim(); EchoMuseRuntime.applyAutoNightDim(12) }
    @Test fun initialStateFollowsHourForEveryHour() {
        for (h in 0..23) assertEquals("hour $h", h in 0..6 || h in 22..23, EchoMuseUiState().withAutoNightDim(h).nightDimEnabled)
    }

    @Test fun boundariesSwitchAtTwentyTwoAndSeven() {
        try {
            EchoMuseRuntime.applyAutoNightDim(21); assertFalse(dim())
            EchoMuseRuntime.applyAutoNightDim(22); assertTrue(dim())
            listOf(23, 0, 6).forEach { EchoMuseRuntime.applyAutoNightDim(it); assertTrue("hour $it", dim()) }
            EchoMuseRuntime.applyAutoNightDim(7); assertFalse(dim())
        } finally { resetToDay() }
    }

    @Test fun manualToggleHoldsUntilNextBoundary() {
        try {
            EchoMuseRuntime.applyAutoNightDim(21); EchoMuseRuntime.applyAutoNightDim(23); assertTrue(dim())
            EchoMuseRuntime.toggleNightDim()
            listOf(23, 0, 6, 7, 21).forEach { EchoMuseRuntime.applyAutoNightDim(it); assertFalse("hour $it", dim()) }
            EchoMuseRuntime.applyAutoNightDim(22); assertTrue(dim())
            EchoMuseRuntime.applyAutoNightDim(7); EchoMuseRuntime.toggleNightDim()
            listOf(21, 22).forEach { EchoMuseRuntime.applyAutoNightDim(it); assertTrue("hour $it", dim()) }
            EchoMuseRuntime.applyAutoNightDim(7); assertFalse(dim())
        } finally { resetToDay() }
    }

    @Test fun sameDayOrNightReturnsSameInstance() {
        val day = EchoMuseUiState().withAutoNightDim(10)
        val night = EchoMuseUiState().withAutoNightDim(23)
        assertSame(day, day.withAutoNightDim(21))
        assertSame(night, night.withAutoNightDim(0))
        assertSame(night, night.withAutoNightDim(6))
        try {
            EchoMuseRuntime.applyAutoNightDim(10); val before = EchoMuseRuntime.state.value
            EchoMuseRuntime.applyAutoNightDim(15); assertSame(before, EchoMuseRuntime.state.value)
        } finally { resetToDay() }
    }
}
