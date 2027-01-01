package jp.nuits.echomuse.ui

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class TmFriendsPageTest {
    private val html = File("src/main/assets/tm-tama-friends/index.html").readText()
    private fun has(pattern: String) = Regex(pattern).containsMatchIn(html)

    @Test fun heavyBackdropBlurIsNotUsed() {
        assertFalse(html.contains("backdrop-filter"))
    }

    @Test fun setCalmIsDefinedAndPausesSceneAndKohakuAtNight() {
        assertTrue(has("""window\.setCalm\s*="""))
        assertTrue(has("""body\.calm\b"""))
        assertTrue(has("""body\.calm\s+#scene\s*,\s*body\.calm\s+#kohaku\s*\{[^}]*animation-play-state\s*:\s*paused"""))
    }

    @Test fun animationsAreNotStepped() {
        assertFalse(has("""steps\s*\("""))
    }

    @Test fun weatherRetriesAfter5MinAndRefreshesAfter60MinViaTimeout() {
        assertTrue(has("""WEATHER_RETRY_MS\s*=\s*5\s*\*\s*60\s*\*\s*1000\b"""))
        assertTrue(has("""WEATHER_INTERVAL_MS\s*=\s*60\s*\*\s*60\s*\*\s*1000\b"""))
        assertTrue(has("""let\s+next\s*=\s*WEATHER_RETRY_MS\b"""))
        assertTrue(has("""next\s*=\s*WEATHER_INTERVAL_MS\b"""))
        assertTrue(has("""setTimeout\(\s*updateWeather\s*,\s*next\s*\)"""))
    }

    @Test fun weatherFetchAbortsAfter30SecondsAndIsNotScheduledByInterval() {
        assertTrue(has("""AbortSignal\.timeout\(\s*(30000|30\s*\*\s*1000)\s*\)"""))
        assertFalse(has("""setInterval\(\s*updateWeather\b"""))
    }
}
