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

    @Test fun weatherCodesMapToWindowEffectKinds() {
        val fn = html.substringAfter("function weatherFx(code) {").substringBefore("\n}")
        fun kindOf(code: Int) = Regex("""\[([\d,\s]+)]\.includes\(code\)\) return '(\w+)'""").findAll(fn)
            .firstOrNull { m -> m.groupValues[1].split(',').map { it.trim().toInt() }.contains(code) }?.groupValues?.get(2) ?: ""
        listOf(51, 53, 55, 56, 57).forEach { assertEquals("drizzle", kindOf(it)) }
        listOf(61, 63, 65, 66, 67, 80, 81, 82, 95, 96, 99).forEach { assertEquals("rain", kindOf(it)) }
        listOf(71, 73, 75, 77, 85, 86).forEach { assertEquals("snow", kindOf(it)) }
        listOf(0, 1, 2, 3, 45, 48, 999).forEach { assertEquals("", kindOf(it)) }
    }

    @Test fun windowOverlayHidesWhenCalmOrWithoutEffectAndIgnoresTaps() {
        assertTrue(has("""body\.calm\s+\.fall\s*\{[^}]*display\s*:\s*none"""))
        assertTrue(has("""#outside\s*\{[^}]*display\s*:\s*none"""))
        assertTrue(has("""#outside\[data-fx\]\s*\{[^}]*display\s*:\s*block"""))
        assertTrue(has("""#outside\s*\{[^}]*pointer-events\s*:\s*none"""))
        assertTrue(has("""body\.night\s+#outside\s*\{[^}]*clip-path\s*:\s*polygon\("""))
        assertFalse(has("""#outside[^{]*\{[^}]*(steps|backdrop-filter|transition)"""))
    }

    @Test fun failedOrEmptyForecastClearsWindowEffect() {
        val nulls = Regex("""(?<!let )forecast = null;""").findAll(html).count()
        val cleared = Regex("""forecast = null;\s*closeWeek\(\);\s*setWeatherFx\(''\);""").findAll(html).count()
        assertTrue(nulls > 0 && nulls == cleared)
    }

    @Test fun bubbleLinesFollowTheTimeOfDay() {
        val fn = html.substringAfter("function bubbleLines(hour) {").substringBefore("\n}")
        val bands = Regex("""if \(hour >= (\d+) && hour < (\d+)\) return \['([^']+)'""").findAll(fn)
            .map { Triple(it.groupValues[1].toInt(), it.groupValues[2].toInt(), it.groupValues[3]) }.toList()
        val fallback = Regex("""\n  return \['([^']+)'""").find(fn)!!.groupValues[1]
        fun first(hour: Int) = bands.firstOrNull { hour >= it.first && hour < it.second }?.third ?: fallback
        for (hour in 0..23) {
            val expected = when (hour) { in 5..9 -> "おはよう！"; in 10..16 -> "いっしょに聴こう♪"; in 17..21 -> "おかえり！"; else -> "おやすみ♪" }
            assertEquals("hour $hour", expected, first(hour))
        }
        assertTrue(has("""bubbleLines\(new Date\(\)\.getHours\(\)\)""") && has("""bubble\.textContent\s*=\s*lines\["""))
    }

    private val characters = html.substringAfter("const CHARACTERS = {").substringBefore("\n};")
    private fun person(name: String) = characters.substringAfter("  $name: {").substringBefore("\n  },")
    private fun boxOf(name: String, mode: String): List<Double> {
        val block = person(name).substringAfter("$mode: {")
        return Regex("""box: \[([^\]]+)]""").find(block)!!.groupValues[1].split(',').map { it.trim().toDouble() }
    }

    @Test fun characterBoxesStayInsidePictureAndDoNotOverlap() {
        for (mode in listOf("day", "night")) {
            val boxes = listOf("guitar", "vocal", "keys").map { it to boxOf(it, mode) }
            for ((name, b) in boxes) {
                assertEquals(name, 4, b.size)
                assertTrue("$mode $name", b[0] >= 0 && b[2] <= 100 && b[1] >= 0 && b[3] <= 100)
                assertTrue("$mode $name", b[0] < b[2] && b[1] < b[3])
            }
            for (i in boxes.indices) for (j in i + 1 until boxes.size) {
                val a = boxes[i].second
                val c = boxes[j].second
                val overlap = a[0] < c[2] && c[0] < a[2] && a[1] < c[3] && c[1] < a[3]
                assertFalse("$mode ${boxes[i].first}/${boxes[j].first}", overlap)
            }
        }
    }

    @Test fun eachCharacterHasThreeShortLines() {
        for (name in listOf("guitar", "vocal", "keys")) {
            val lines = Regex("""'([^']+)'""").findAll(person(name).substringAfter("lines: [").substringBefore("]"))
                .map { it.groupValues[1] }.toList()
            assertEquals(name, 3, lines.size)
            lines.forEach { assertTrue("$name $it", it.codePointCount(0, it.length) <= 12) }
        }
    }

    @Test fun cardTapsKeepEncoreAndOnlyEncoreMovesKohaku() {
        assertTrue(has("""closest\('\.card, #kohaku'\)"""))
        assertTrue(has("""document\.body\.addEventListener\('click', onTap\)"""))
        assertEquals(1, Regex("""kohakuJump\.animate\(""").findAll(html).count())
        assertTrue(html.substringAfter("function encore() {").substringBefore("\n}").contains("kohakuJump.animate("))
        assertFalse(html.substringAfter("function react(name) {").substringBefore("\n}").contains("kohaku"))
    }

    @Test fun jumpMovesTheBoxSoTheEndlessBounceStaysOnTheCompositor() {
        assertFalse(has("""\bkohaku\.animate\("""))
        assertTrue(has("""<div id="kohakuJump"><img id="kohaku"[^>]*></div>"""))
        assertTrue(has("""#kohaku\s*\{[^}]*animation\s*:\s*bounce"""))
        assertFalse(has("""#kohakuJump\s*\{[^}]*animation"""))
    }

    @Test fun statsPanelUsesTextContentAndClosesInOnePlace() {
        val section = html.substringAfter("// Device stats from the app").substringBefore("function addNote")
        assertFalse(section.contains("innerHTML"))
        assertTrue(has("""STATS_OPEN_MS\s*=\s*20\s*\*\s*1000\b"""))
        val close = section.substringAfter("function closeStats").substringBefore("\n}")
        assertTrue(close.contains("clearInterval") && close.contains("clearTimeout"))
        assertTrue(html.contains("clockCard.addEventListener('click', toggleStats)"))
    }

    @Test fun clockTapNoLongerReachesTheKohakuReaction() {
        assertTrue(section("function toggleStats").contains("e.stopPropagation()"))
    }

    private fun section(start: String) = html.substringAfter(start).substringBefore("\n}")
}
