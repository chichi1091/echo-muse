package jp.nuits.echomuse.service

import java.io.StringReader
import java.time.OffsetDateTime
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class CalendarFeedTest {
    private val tokyo = ZoneId.of("Asia/Tokyo")
    private val base = "https://calendar.google.com/calendar/ical/test%40example.com/private-"
    private val url = base + "00000000000000000000/basic.ics"
    private val w1 = "2027-01-01T00:00+09:00"
    private val w4 = "2027-01-04T00:00+09:00"
    private val w5 = "2027-01-05T00:00+09:00"
    private val w7 = "2027-01-07T00:00+09:00"
    private val w8 = "2027-01-08T00:00+09:00"
    private val w10 = "2027-01-10T00:00+09:00"
    private val t = "DTSTART;TZID=Asia/Tokyo:20270104T090000"

    private fun ms(s: String) = OffsetDateTime.parse(s).toInstant().toEpochMilli()
    private fun ev(title: String, s: String, e: String, allDay: Boolean = false) = CalendarEvent(title, ms(s), ms(e), allDay)
    private fun morning(d: Int) = ev("朝", "2027-01-%02dT09:00+09:00".format(d), "2027-01-%02dT10:00+09:00".format(d))
    private fun events(text: String, from: String = w4, to: String = w5, zone: ZoneId = tokyo) = CalendarFeed.parse(StringReader(text), zone, ms(from), ms(to))
    private fun v(vararg p: String, uid: String = "x"): List<String> = listOf("BEGIN:VEVENT", "UID:$uid") + p + "END:VEVENT"
    private fun feed(vararg parts: List<String>) = (listOf("BEGIN:VCALENDAR", "VERSION:2.0") + parts.flatMap { it } + "END:VCALENDAR").joinToString("\r\n", postfix = "\r\n")
    private fun series(start: String, vararg extra: String, title: String = "朝") = v("SUMMARY:$title", "DTSTART;TZID=Asia/Tokyo:$start", "DURATION:PT1H", *extra)
    private fun daily(vararg extra: String) = series("20270101T090000", *extra)
    private fun one(text: String, s: String, e: String) = v("SUMMARY:$text", "DTSTART;TZID=Asia/Tokyo:$s", "DTEND;TZID=Asia/Tokyo:$e")

    @Test fun urlFormRulesAndCountLimit() {
        fun u(n: Int) = base + n.toString().padStart(20, '0') + "/basic.ics"
        assertTrue(CalendarFeed.isValidUrl(url))
        listOf(
            url.replace("https:", "http:"), url.replace("calendar.google.com", "calendar.google.com.evil.example"),
            url.replace("calendar.google.com", "example.com"), url.replace("https://", "https://calendar.google.com@evil.example/"),
            url.replace("calendar.google.com", "calendar.google.com:443"), url.replace("https://", "https://user@"),
            url + "?x=1", url + "#frag", "",
        ).forEach { assertFalse(it, CalendarFeed.isValidUrl(it)) }
        assertEquals(5, CalendarFeed.parseUrls((1..5).joinToString("\n") { u(it) })?.size)
        assertNull(CalendarFeed.parseUrls((1..6).joinToString("\n") { u(it) }))
        assertNull(CalendarFeed.parseUrls(u(1) + "\n" + url.replace("https:", "http:")))
        assertEquals(emptyList<String>(), CalendarFeed.parseUrls(" \n\n"))
    }

    @Test fun singleEventsAllDayAndWindowEdges() {
        assertEquals(listOf(ev("定例", "2027-01-04T10:00+09:00", "2027-01-04T11:00+09:00")),
            events(feed(v("SUMMARY:定例", "DTSTART:20270104T010000Z", "DTEND:20270104T020000Z"))))
        assertEquals(listOf(ev("NY", "2027-01-04T23:00+09:00", "2027-01-05T00:00+09:00")),
            events(feed(v("SUMMARY:NY", "DTSTART;TZID=America/New_York:20270104T090000", "DTEND;TZID=America/New_York:20270104T100000"))))
        // A floating time is read in the device zone: 09:00 in New York is 23:00 JST.
        assertEquals(listOf(ev("浮動", "2027-01-04T23:00+09:00", "2027-01-05T00:00+09:00")),
            events(feed(v("SUMMARY:浮動", "DTSTART:20270104T090000", "DTEND:20270104T100000")), zone = ZoneId.of("America/New_York")))
        assertEquals(listOf(ev("休み", w4, w5, true)), events(feed(v("SUMMARY:休み", "DTSTART;VALUE=DATE:20270104", "DTEND;VALUE=DATE:20270105"))))
        assertEquals(listOf(ev("旅行", "2027-01-03T00:00+09:00", "2027-01-06T00:00+09:00", true)),
            events(feed(v("SUMMARY:旅行", "DTSTART;VALUE=DATE:20270103", "DTEND;VALUE=DATE:20270106"))))
        assertEquals(listOf(ev("深夜", "2027-01-03T22:00+09:00", "2027-01-04T01:30+09:00")), events(feed(one("深夜", "20270103T220000", "20270104T013000"))))
        assertEquals(listOf(ev("短", "2027-01-04T10:00+09:00", "2027-01-04T11:30+09:00")),
            events(feed(v("SUMMARY:短", "DTSTART;TZID=Asia/Tokyo:20270104T100000", "DURATION:PT1H30M"))))
        // The window is half-open: ending at its start or starting at its end is outside.
        val edge = feed(one("前", "20270103T230000", "20270104T000000"), one("始", "20270104T000000", "20270104T010000"), one("後", "20270105T000000", "20270105T010000"))
        assertEquals(listOf(ev("始", "2027-01-04T00:00+09:00", "2027-01-04T01:00+09:00")), events(edge))
    }

    @Test fun recurrenceDailyWeeklyMonthlyYearlyCountUntilExdate() {
        assertEquals(listOf(morning(4), morning(5), morning(6)), events(feed(daily("RRULE:FREQ=DAILY")), w4, w7))
        val weekly = v("SUMMARY:週", "DTSTART;TZID=Asia/Tokyo:20270104T100000", "DTEND;TZID=Asia/Tokyo:20270104T110000", "RRULE:FREQ=WEEKLY;BYDAY=MO,WE")
        assertEquals(listOf(ev("週", "2027-01-04T10:00+09:00", "2027-01-04T11:00+09:00"), ev("週", "2027-01-06T10:00+09:00", "2027-01-06T11:00+09:00")), events(feed(weekly), w4, w8))
        val monthly = v("SUMMARY:月次", "DTSTART;TZID=Asia/Tokyo:20261115T090000", "DURATION:PT1H", "RRULE:FREQ=MONTHLY")
        assertEquals(listOf(ev("月次", "2027-01-15T09:00+09:00", "2027-01-15T10:00+09:00")), events(feed(monthly), w1, "2027-02-01T00:00+09:00"))
        assertEquals(listOf(ev("毎年", w4, w5, true)), events(feed(v("SUMMARY:毎年", "DTSTART;VALUE=DATE:20250104", "RRULE:FREQ=YEARLY"))))
        assertEquals(listOf(morning(1), morning(2)), events(feed(daily("RRULE:FREQ=DAILY;COUNT=2")), w1, w10))
        // UNTIL is inclusive: 09:00 JST on Jan 3 is 00:00Z.
        assertEquals(listOf(morning(1), morning(2), morning(3)), events(feed(daily("RRULE:FREQ=DAILY;UNTIL=20270103T000000Z")), w1, w10))
        assertEquals(listOf(morning(1), morning(3)), events(feed(daily("RRULE:FREQ=DAILY;COUNT=3", "EXDATE;TZID=Asia/Tokyo:20270102T090000")), w1, w10))
    }

    @Test fun changesAndCancellationsFollowTheMaster() {
        val master = series("20270104T090000", "RRULE:FREQ=DAILY;COUNT=3")
        val change = v("SUMMARY:朝(変更)", "RECURRENCE-ID;TZID=Asia/Tokyo:20270105T090000", "DTSTART;TZID=Asia/Tokyo:20270105T140000", "DURATION:PT1H")
        val expected = listOf(morning(4), ev("朝(変更)", "2027-01-05T14:00+09:00", "2027-01-05T15:00+09:00"), morning(6))
        assertEquals(expected, events(feed(master, change), w4, w7))
        assertEquals(expected, events(feed(change, master), w4, w7))
        // Moved out of the window: the occurrence is gone.
        val outOf = v("SUMMARY:移動", "RECURRENCE-ID;TZID=Asia/Tokyo:20270105T090000", "DTSTART;TZID=Asia/Tokyo:20270109T090000", "DURATION:PT1H")
        assertEquals(listOf(morning(4), morning(6)), events(feed(master, outOf), w4, w7))
        // Moved into the window from outside it.
        val early = series("20270101T090000", "RRULE:FREQ=DAILY;COUNT=5")
        val into = v("SUMMARY:移動", "RECURRENCE-ID;TZID=Asia/Tokyo:20270102T090000", "DTSTART;TZID=Asia/Tokyo:20270104T160000", "DURATION:PT1H")
        assertEquals(listOf(morning(4), ev("移動", "2027-01-04T16:00+09:00", "2027-01-04T17:00+09:00")), events(feed(early, into), w4, w5))
        // Cancelled occurrence and cancelled single event.
        val cancel = v("RECURRENCE-ID;TZID=Asia/Tokyo:20270105T090000", "DTSTART;TZID=Asia/Tokyo:20270105T090000", "DURATION:PT1H", "STATUS:CANCELLED")
        val single = v("SUMMARY:中止", "DTSTART;TZID=Asia/Tokyo:20270104T120000", "DURATION:PT1H", "STATUS:CANCELLED")
        assertEquals(listOf(morning(4), morning(6)), events(feed(master, cancel, single), w4, w7))
    }

    @Test fun seriesFromYesterdayAndDaylightSaving() {
        val night = v("SUMMARY:夜勤", "DTSTART;TZID=Asia/Tokyo:20270102T220000", "DTEND;TZID=Asia/Tokyo:20270103T020000", "RRULE:FREQ=DAILY;COUNT=5")
        assertEquals(listOf(ev("夜勤", "2027-01-03T22:00+09:00", "2027-01-04T02:00+09:00"), ev("夜勤", "2027-01-04T22:00+09:00", "2027-01-05T02:00+09:00")), events(feed(night)))
        // US DST starts 2026-03-08: 09:00 New York is 23:00 JST before it and 22:00 JST after it.
        val weekly = v("SUMMARY:週次", "DTSTART;TZID=America/New_York:20260301T090000", "DURATION:PT1H", "RRULE:FREQ=WEEKLY")
        assertEquals(listOf(
            ev("週次", "2026-03-01T23:00+09:00", "2026-03-02T00:00+09:00"),
            ev("週次", "2026-03-08T22:00+09:00", "2026-03-08T23:00+09:00"),
            ev("週次", "2026-03-15T22:00+09:00", "2026-03-15T23:00+09:00"),
        ), events(feed(weekly), "2026-02-28T00:00+09:00", "2026-03-16T00:00+09:00"))
    }

    @Test fun foldingEscapesAndEightyCharacterTitles() {
        assertEquals("定例会議の準備", events(feed(v("SUMMARY:定例会", " 議の準備", t, "DURATION:PT1H"))).single().title)
        assertEquals("タマフレンズ", events(feed(v("SUMMARY:タマ", "\tフレンズ", t, "DURATION:PT1H"))).single().title)
        val escaped = events(feed(v("SUMMARY:A\\, B\\; C\\nD\\\\E", t, "DURATION:PT1H"))).single().title
        // \n may show as a newline or a space on the one-line screen; both are accepted.
        assertTrue(escaped, Regex("A, B; C\\s+D\\\\E").matches(escaped))
        fun title(n: Int) = events(feed(v("SUMMARY:" + "あ".repeat(n), t, "DURATION:PT1H"))).single().title
        assertEquals("あ".repeat(80), title(80))
        assertEquals("あ".repeat(80), title(85))
    }

    @Test fun brokenEventSkippedOthersReadAndSubDailyIgnored() {
        val text = feed(
            v("SUMMARY:壊れ1", "DURATION:PT1H"),
            v("SUMMARY:壊れ2", "DTSTART:2027ZZZZ", "DURATION:PT1H"),
            v("SUMMARY:壊れ3", t, "DURATION:PT1H", "RRULE:FREQ=BOGUS"),
            listOf("not a property line"),
            one("元気", "20270104T120000", "20270104T130000"),
            series("20270104T090000", "RRULE:FREQ=HOURLY"), series("20270104T090000", "RRULE:FREQ=MINUTELY"), series("20270104T090000", "RRULE:FREQ=SECONDLY"),
        )
        assertEquals(listOf(ev("元気", "2027-01-04T12:00+09:00", "2027-01-04T13:00+09:00")), events(text))
        val many = (0 until 250).map { i -> v("SUMMARY:n$i", "DTSTART:" + "20270104T%02d%02d00Z".format(i / 60, i % 60), "DURATION:PT1M") }
        val kept = events(feed(*many.toTypedArray()))
        assertEquals(200, kept.size)
        assertEquals("n0", kept.first().title)
        assertEquals("n199", kept.last().title)
    }

    @Test fun countEndedBeforeWindowIsEmptyAndBulkRuleKeepsEarlierSingle() {
        assertEquals(emptyList<CalendarEvent>(), events(feed(daily("RRULE:FREQ=DAILY;COUNT=2"))))
        assertEquals(emptyList<CalendarEvent>(), events(feed(v("SUMMARY:二日", "DTSTART;VALUE=DATE:20270101", "RRULE:FREQ=DAILY;COUNT=2"))))
        // 1440 instances a day; the single event sits after the rule in the file but starts first.
        val every = "RRULE:FREQ=DAILY;BYHOUR=" + (0..23).joinToString(",") + ";BYMINUTE=" + (0..59).joinToString(",")
        val feedText = feed(v("SUMMARY:毎分", "DTSTART;TZID=Asia/Tokyo:20270101T000000", "DURATION:PT1M", every), one("早", "20270103T230000", "20270104T001000"))
        val kept = events(feedText)
        assertTrue(kept.size <= 200)
        assertEquals("早", kept.first().title)
        assertEquals(kept.sortedBy { it.startMs }, kept)
    }

    @Test fun explosiveRuleIsDroppedAndOthersSurvive() {
        fun list(r: IntRange) = r.joinToString(",")
        val time = ";BYHOUR=${list(0..23)};BYMINUTE=${list(0..59)};BYSECOND=${list(0..59)}"
        listOf(
            "FREQ=YEARLY;BYYEARDAY=${list(1..366)}$time",
            "FREQ=YEARLY;BYMONTH=${list(1..12)};BYMONTHDAY=${list(1..31)}$time".lowercase(),
            "FREQ=DAILY$time",
        ).forEach { rule ->
            val bad = v("SUMMARY:毎秒", "DTSTART;TZID=Asia/Tokyo:20200101T000000", "RRULE:$rule", uid = "bad")
            assertEquals(listOf(morning(4)), events(feed(bad, daily("RRULE:FREQ=DAILY"))))
        }
        // Dense but ordinary rules still work.
        val days = series("20260101T090000", "RRULE:FREQ=YEARLY;BYMONTH=${list(1..12)};BYMONTHDAY=${list(1..31)}")
        assertEquals(listOf(morning(4)), events(feed(days)))
    }

    @Test fun unreadableInputThrowsWithoutFeedText() {
        val feedText = "秘密の題名 https://calendar.google.com/x"
        listOf(
            "",
            "<html><body>$feedText</body></html>",
            "BEGIN:VCALENDAR\r\nBEGIN:VEVENT\r\nUID:x\r\nSUMMARY:$feedText\r\nDTSTART:20270104T010000Z\r\nEND:VEVENT\r\n",
            "BEGIN:VCALENDAR\r\nSUMMARY:$feedText\r\nDTSTART:2027",
        ).forEach { text ->
            val e = assertThrows(CalendarFormatException::class.java) { events(text) }
            assertFalse(e.message.orEmpty().contains("秘密"))
            assertFalse(e.message.orEmpty().contains("calendar.google"))
        }
    }
}
