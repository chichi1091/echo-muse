package jp.nuits.echomuse.service

import java.io.Reader
import java.net.URI
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.TimeZone
import org.dmfs.rfc5545.DateTime
import org.dmfs.rfc5545.recur.Freq
import org.dmfs.rfc5545.recur.RecurrenceRule

/**
 * One occurrence to show. Times are epoch milliseconds; an all-day event spans local midnight to
 * local midnight in the zone it was read with, and [endMs] is exclusive.
 */
data class CalendarEvent(val title: String, val startMs: Long, val endMs: Long, val allDay: Boolean) {
    // The title is private data, so keep it out of accidental log lines.
    override fun toString(): String = "CalendarEvent(allDay=$allDay)"
}

/** The feed is not a complete iCalendar stream. The message is fixed so it can never carry feed text. */
class CalendarFormatException : Exception("invalid calendar")

/**
 * Pure iCalendar reading: no Android classes, no network. Streams line by line and keeps only
 * the events that touch the requested window.
 */
object CalendarFeed {
    const val MAX_URLS = 5
    const val MAX_LINE_CHARS = 64 * 1024
    const val MAX_EVENTS = 200
    const val MAX_TITLE_CHARS = 80
    const val MAX_INSTANCES_PER_RULE = 100_000
    /** Iterations across every series of one feed, so many rules cannot add up to a long stall. */
    const val MAX_TOTAL_INSTANCES = 500_000
    private const val MAX_SERIES = 2_000
    private const val MAX_OVERRIDES = 2_000
    private const val MAX_EXDATES = 5_000
    private const val MAX_RULE_COMBINATIONS = 5_000L
    private const val MAX_URL_CHARS = 512
    const val UNTITLED = "（題名なし）"

    // Keep in sync with scripts/set-calendar-url.sh.
    private val ORDER = compareBy<CalendarEvent>({ it.startMs }, { it.endMs }, { it.title })

    /** Keeps the [MAX_EVENTS] that sort first, the same cut as the final result, once the list grows past twice that. */
    private fun trim(out: MutableList<CalendarEvent>) {
        if (out.size <= MAX_EVENTS * 2) return
        out.sortWith(ORDER)
        out.subList(MAX_EVENTS, out.size).clear()
    }

    private val URL_PATH = Regex("^/calendar/ical/[A-Za-z0-9._%+-]{1,200}/(private-[0-9a-f]{20,64}|public)/basic\\.ics$")

    /** Accepts only the iCal address Google hands out, so nothing else is ever fetched. */
    fun isValidUrl(url: String): Boolean {
        if (url.isEmpty() || url.length > MAX_URL_CHARS) return false
        val uri = try { URI(url) } catch (_: Exception) { return false }
        return uri.scheme == "https" &&
            uri.host == "calendar.google.com" &&
            uri.port == -1 &&
            uri.rawUserInfo == null &&
            uri.rawQuery == null &&
            uri.rawFragment == null &&
            uri.rawPath != null && URL_PATH.matches(uri.rawPath)
    }

    /**
     * Newline separated addresses, or null when there are more than [MAX_URLS] or any is invalid.
     * Blank input is a valid empty list, which means "remove".
     */
    fun parseUrls(text: String): List<String>? {
        // Commas cannot occur in an accepted address, so tolerating them loses nothing.
        val urls = text.split('\n', '\r', ',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (urls.size > MAX_URLS) return null
        if (!urls.all(::isValidUrl)) return null
        return urls
    }

    /**
     * Events overlapping [windowStartMs, windowEndMs), in start order, at most [MAX_EVENTS].
     * Malformed events are skipped. Throws [CalendarFormatException] if the stream is not a complete
     * VCALENDAR.
     */
    fun parse(reader: Reader, zone: ZoneId, windowStartMs: Long, windowEndMs: Long): List<CalendarEvent> {
        val lines = IcsLines(reader)
        val out = ArrayList<CalendarEvent>()
        val masters = ArrayList<Raw>()
        val overridden = HashMap<String, HashSet<String>>()
        var overrideCount = 0
        var first = true
        var last = ""
        var cur: Raw? = null
        var alarmDepth = 0

        fun addSingle(raw: Raw) {
            val span = span(raw, zone) ?: return
            if (!overlaps(span.startMs, span.endMs, windowStartMs, windowEndMs)) return
            out.add(CalendarEvent(cleanTitle(raw.summary), span.startMs, span.endMs, span.allDay))
            trim(out)
        }

        fun finish(raw: Raw) {
            val recurrenceId = raw.recurrenceId
            if (recurrenceId != null) {
                if (overrideCount++ < MAX_OVERRIDES) {
                    overridden.getOrPut(raw.uid.orEmpty()) { HashSet() }.add(keyOf(recurrenceId))
                    if (!raw.cancelled) addSingle(raw)
                }
                return
            }
            if (raw.cancelled || raw.dtstart == null) return
            if (raw.rrule == null) {
                addSingle(raw)
            } else if (masters.size < MAX_SERIES) {
                masters.add(raw)
            }
        }

        while (true) {
            val line = lines.next() ?: break
            if (line.isBlank()) continue
            if (first) {
                if (!line.trim().equals("BEGIN:VCALENDAR", ignoreCase = true)) throw CalendarFormatException()
                first = false
            }
            last = line
            val prop = Prop.of(line) ?: continue
            when (prop.name) {
                "BEGIN" -> when (prop.value.trim().uppercase()) {
                    "VEVENT" -> { cur = Raw(); alarmDepth = 0 }
                    "VALARM" -> if (cur != null) alarmDepth++
                }
                "END" -> when (prop.value.trim().uppercase()) {
                    "VEVENT" -> { cur?.let(::finish); cur = null; alarmDepth = 0 }
                    "VALARM" -> if (alarmDepth > 0) alarmDepth--
                }
                else -> if (alarmDepth == 0) cur?.accept(prop, zone)
            }
        }
        if (first || !last.trim().equals("END:VCALENDAR", ignoreCase = true)) throw CalendarFormatException()

        val budget = IntArray(1) { MAX_TOTAL_INSTANCES }
        for (master in masters) {
            if (budget[0] <= 0) break
            val excluded = HashSet<String>(master.exdates)
            overridden[master.uid.orEmpty()]?.let { excluded.addAll(it) }
            expand(master, zone, windowStartMs, windowEndMs, excluded, out, budget)
        }
        return out.sortedWith(ORDER).take(MAX_EVENTS)
    }

    private fun overlaps(startMs: Long, endMs: Long, winStart: Long, winEnd: Long): Boolean =
        startMs < winEnd && (endMs > winStart || (endMs == startMs && startMs >= winStart))

    // ---- text ----

    internal fun cleanTitle(raw: String?): String {
        if (raw == null) return UNTITLED
        val text = unescape(raw)
        val sb = StringBuilder(text.length)
        for (c in text) {
            sb.append(if (Character.isISOControl(c) || c == '\u2028' || c == '\u2029') ' ' else c)
        }
        val clean = sb.toString().trim()
        if (clean.isEmpty()) return UNTITLED
        if (clean.codePointCount(0, clean.length) <= MAX_TITLE_CHARS) return clean
        return clean.substring(0, clean.offsetByCodePoints(0, MAX_TITLE_CHARS)).trimEnd()
    }

    private fun unescape(s: String): String {
        if (s.indexOf('\\') < 0) return s
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                val n = s[i + 1]
                sb.append(if (n == 'n' || n == 'N') '\n' else n)
                i += 2
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    /** Unfolded lines. Over-long lines are cut at [MAX_LINE_CHARS] instead of failing the feed. */
    private class IcsLines(private val reader: Reader) {
        private val buf = CharArray(8192)
        private var len = 0
        private var pos = 0
        private var peeked: String? = null
        private var hasPeek = false

        private fun read(): Int {
            if (pos >= len) {
                len = reader.read(buf, 0, buf.size)
                pos = 0
                if (len <= 0) { len = 0; return -1 }
            }
            return buf[pos++].code
        }

        private fun physical(): String? {
            val sb = StringBuilder()
            var any = false
            while (true) {
                val c = read()
                if (c < 0) return if (any) sb.toString() else null
                any = true
                if (c == '\n'.code) return sb.toString()
                if (c == '\r'.code) continue
                if (sb.length < MAX_LINE_CHARS) sb.append(c.toChar())
            }
        }

        fun next(): String? {
            val head = (if (hasPeek) peeked else physical()) ?: return null
            hasPeek = false
            val sb = StringBuilder(head)
            while (true) {
                val nxt = physical()
                if (nxt == null) { hasPeek = true; peeked = null; break }
                if (nxt.isNotEmpty() && (nxt[0] == ' ' || nxt[0] == '\t')) {
                    if (sb.length < MAX_LINE_CHARS) sb.append(nxt, 1, minOf(nxt.length, 1 + MAX_LINE_CHARS - sb.length))
                } else {
                    hasPeek = true
                    peeked = nxt
                    break
                }
            }
            return sb.toString()
        }
    }

    private class Prop(val name: String, val params: String, val value: String) {
        companion object {
            private val WANTED = setOf(
                "BEGIN", "END", "UID", "SUMMARY", "DTSTART", "DTEND", "DURATION", "RRULE",
                "EXDATE", "RECURRENCE-ID", "STATUS",
            )

            fun of(line: String): Prop? {
                var i = 0
                while (i < line.length && line[i] != ';' && line[i] != ':') i++
                if (i >= line.length) return null
                val name = line.substring(0, i).trim().uppercase()
                if (name !in WANTED) return null
                var quoted = false
                var j = i
                while (j < line.length) {
                    val c = line[j]
                    if (c == '"') quoted = !quoted
                    else if (c == ':' && !quoted) break
                    j++
                }
                if (j >= line.length) return null
                return Prop(name, if (line[i] == ';') line.substring(i + 1, j) else "", line.substring(j + 1))
            }
        }

        fun param(key: String): String? {
            var quoted = false
            var start = 0
            val parts = ArrayList<String>()
            for (k in params.indices) {
                val c = params[k]
                if (c == '"') quoted = !quoted
                else if (c == ';' && !quoted) { parts.add(params.substring(start, k)); start = k + 1 }
            }
            parts.add(params.substring(start))
            for (p in parts) {
                val eq = p.indexOf('=')
                if (eq > 0 && p.substring(0, eq).trim().equals(key, ignoreCase = true)) {
                    return p.substring(eq + 1).trim().trim('"')
                }
            }
            return null
        }
    }

    private sealed interface IcsTime
    private data class IcsDate(val date: LocalDate) : IcsTime
    private data class IcsInstant(val ms: Long, val zone: ZoneId) : IcsTime

    private class Raw {
        var uid: String? = null
        var summary: String? = null
        var dtstart: IcsTime? = null
        var dtend: IcsTime? = null
        var durationSeconds: Long? = null
        var rrule: String? = null
        val exdates = HashSet<String>()
        var recurrenceId: IcsTime? = null
        var cancelled = false

        fun accept(p: Prop, zone: ZoneId) {
            when (p.name) {
                "UID" -> uid = p.value.trim()
                "SUMMARY" -> summary = p.value
                "DTSTART" -> dtstart = parseTime(p, p.value, zone)
                "DTEND" -> dtend = parseTime(p, p.value, zone)
                "DURATION" -> durationSeconds = parseDuration(p.value.trim())
                "RRULE" -> rrule = p.value.trim()
                "RECURRENCE-ID" -> recurrenceId = parseTime(p, p.value, zone)
                "STATUS" -> cancelled = p.value.trim().equals("CANCELLED", ignoreCase = true)
                "EXDATE" -> for (v in p.value.split(',')) {
                    if (exdates.size >= MAX_EXDATES) break
                    parseTime(p, v, zone)?.let { exdates.add(keyOf(it)) }
                }
            }
        }
    }

    private val DATE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")

    private fun parseTime(p: Prop, raw: String, deviceZone: ZoneId): IcsTime? {
        val v = raw.trim()
        return try {
            if (p.param("VALUE").equals("DATE", ignoreCase = true) || v.length == 8) {
                IcsDate(LocalDate.parse(v, DateTimeFormatter.BASIC_ISO_DATE))
            } else if (v.endsWith("Z", ignoreCase = true)) {
                val utc = LocalDateTime.parse(v.dropLast(1), DATE_TIME).toInstant(ZoneOffset.UTC)
                IcsInstant(utc.toEpochMilli(), ZoneOffset.UTC)
            } else {
                // An unknown zone name (e.g. a Windows one) falls back to the device zone.
                val zone = p.param("TZID")?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: deviceZone
                IcsInstant(LocalDateTime.parse(v, DATE_TIME).atZone(zone).toInstant().toEpochMilli(), zone)
            }
        } catch (_: Exception) {
            null
        }
    }

    private val DURATION = Regex("^(-)?P(?:(\\d+)W)?(?:(\\d+)D)?(?:T(?:(\\d+)H)?(?:(\\d+)M)?(?:(\\d+)S)?)?$", RegexOption.IGNORE_CASE)

    private fun parseDuration(v: String): Long? {
        val m = DURATION.matchEntire(v) ?: return null
        if (m.groupValues[1].isNotEmpty()) return null
        fun g(i: Int) = m.groupValues[i].toLongOrNull() ?: 0L
        val seconds = g(2) * 604_800 + g(3) * 86_400 + g(4) * 3_600 + g(5) * 60 + g(6)
        return seconds.takeIf { it < 366L * 86_400 }
    }

    private fun keyOf(t: IcsTime): String = when (t) {
        is IcsDate -> "D${t.date.toEpochDay()}"
        is IcsInstant -> "T${t.ms}"
    }

    /** Start and end of the first occurrence. [days] is the length of an all-day event. */
    private class Span(val startMs: Long, val endMs: Long, val allDay: Boolean, val days: Long)

    private fun span(raw: Raw, zone: ZoneId): Span? {
        val end = raw.dtend
        val dur = raw.durationSeconds
        when (val s = raw.dtstart) {
            is IcsDate -> {
                val startMs = s.date.atStartOfDay(zone).toInstant().toEpochMilli()
                var endDate = when {
                    end is IcsDate -> end.date
                    end is IcsInstant -> Instant.ofEpochMilli(end.ms).atZone(zone).toLocalDate()
                    dur != null -> s.date.plusDays((dur + 86_399) / 86_400)
                    else -> s.date.plusDays(1)
                }
                if (!endDate.isAfter(s.date)) endDate = s.date.plusDays(1)
                val endMs = endDate.atStartOfDay(zone).toInstant().toEpochMilli()
                return Span(startMs, endMs, true, endDate.toEpochDay() - s.date.toEpochDay())
            }
            is IcsInstant -> {
                val endMs = when {
                    end is IcsInstant -> end.ms
                    end is IcsDate -> end.date.atStartOfDay(zone).toInstant().toEpochMilli()
                    dur != null -> s.ms + dur * 1000
                    else -> s.ms
                }
                return Span(s.ms, maxOf(endMs, s.ms), false, 0)
            }
            null -> return null
        }
    }

    /**
     * lib-recur builds a whole interval in memory before the first instance, so a rule multiplying long
     * BY lists (anyone can send one in an invitation) exhausts the heap before any instance limit applies.
     */
    private fun isExplosive(rrule: String): Boolean {
        var combinations = 1L
        for (part in rrule.split(';')) {
            if (!part.trim().startsWith("BY", ignoreCase = true)) continue
            combinations *= part.count { it == ',' } + 1L
            if (combinations > MAX_RULE_COMBINATIONS) return true
        }
        return false
    }

    private fun expand(
        raw: Raw, zone: ZoneId, winStart: Long, winEnd: Long, excluded: Set<String>, out: MutableList<CalendarEvent>, budget: IntArray,
    ) {
        try {
            val rrule = raw.rrule ?: return
            if (isExplosive(rrule)) return
            val rule = RecurrenceRule(rrule, RecurrenceRule.RfcMode.RFC5545_LAX)
            // Sub-daily series would flood a day view and are not something a calendar shows as events.
            if (rule.freq == Freq.SECONDLY || rule.freq == Freq.MINUTELY || rule.freq == Freq.HOURLY) return
            val span = span(raw, zone) ?: return
            val title = cleanTitle(raw.summary)
            val startTime = raw.dtstart
            val it: org.dmfs.rfc5545.recur.RecurrenceRuleIterator
            if (startTime is IcsDate) {
                val d = startTime.date
                it = rule.iterator(DateTime(d.year, d.monthValue - 1, d.dayOfMonth))
                // Begin early enough that an occurrence already in progress is still produced.
                val from = Instant.ofEpochMilli(winStart).atZone(zone).toLocalDate().minusDays(span.days)
                if (from.isAfter(d)) it.fastForward(DateTime(from.year, from.monthValue - 1, from.dayOfMonth))
            } else {
                val tz = TimeZone.getTimeZone((startTime as IcsInstant).zone)
                it = rule.iterator(DateTime(tz, startTime.ms))
                val from = winStart - (span.endMs - span.startMs) - 1
                if (from > startTime.ms) it.fastForward(DateTime(tz, from))
            }
            var n = 0
            var added = 0
            while (it.hasNext() && n++ < MAX_INSTANCES_PER_RULE && budget[0]-- > 0) {
                val dt = it.nextDateTime()
                val start: Long
                val end: Long
                val key: String
                if (span.allDay) {
                    val day = LocalDate.of(dt.year, dt.month + 1, dt.dayOfMonth)
                    start = day.atStartOfDay(zone).toInstant().toEpochMilli()
                    end = day.plusDays(span.days).atStartOfDay(zone).toInstant().toEpochMilli()
                    key = "D${day.toEpochDay()}"
                } else {
                    start = dt.timestamp
                    end = start + (span.endMs - span.startMs)
                    key = "T$start"
                }
                if (start >= winEnd) break
                if (key in excluded || !overlaps(start, end, winStart, winEnd)) continue
                out.add(CalendarEvent(title, start, end, span.allDay))
                trim(out)
                // Later occurrences of this series sort after these, so they cannot make the cut.
                if (++added >= MAX_EVENTS) break
            }
        } catch (_: Exception) {
            // A rule the library rejects drops only this series.
        } catch (_: OutOfMemoryError) {
            // Backstop: lose one series rather than crash again on every start.
        }
    }
}
