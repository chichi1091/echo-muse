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

    @Test fun weekForecastFetchesSevenDaysWithDailyWeatherCode() {
        assertTrue(has("""forecast_days\s*=\s*7\b"""))
        assertTrue(has("""daily\s*=\s*[^&'"\s]*weather_code\b"""))
    }

    @Test fun normalViewShowsOnlyFirstFiveDays() {
        assertTrue(has("""slice\(\s*0\s*,\s*5\s*\)"""))
    }

    @Test fun weekViewClosesAfter15SecondsAndTapDoesNotPropagate() {
        val literal = has("""setTimeout\(\s*\w+\s*,\s*(15000|15\s*\*\s*1000)\s*\)""")
        val viaConst = has("""setTimeout\(\s*\w+\s*,\s*WEEK_OPEN_MS\s*\)""") && has("""WEEK_OPEN_MS\s*=\s*(15000|15\s*\*\s*1000)\b""")
        assertTrue(literal || viaConst)
        assertTrue(has("""stopPropagation\(\s*\)"""))
    }

    @Test fun scheduleUsesTextContentAndAgendaClosesAfter20Seconds() {
        // A missing marker makes the section the whole page, which contains innerHTML, so this fails.
        assertFalse(html.substringAfter("// Schedule from the app").substringBefore("function addNote").contains("innerHTML"))
        assertTrue(has("""window\.setSchedule\s*=""") && has("""AGENDA_OPEN_MS\s*=\s*20\s*\*\s*1000\b"""))
        assertTrue(has("""setTimeout\(\s*closeAgenda\s*,\s*AGENDA_OPEN_MS\s*\)"""))
    }
}
