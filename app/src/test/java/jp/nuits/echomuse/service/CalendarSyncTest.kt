package jp.nuits.echomuse.service

import java.io.File
import java.io.IOException
import java.io.Reader
import java.time.OffsetDateTime
import java.time.ZoneId
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CalendarSyncTest {
    @get:Rule val tmp = TemporaryFolder()
    private val tokyo = ZoneId.of("Asia/Tokyo")
    private val base = "https://calendar.google.com/calendar/ical/test%40example.com/private-"
    private val hour = 60 * 60_000L
    private val t0 = OffsetDateTime.parse("2027-01-04T09:00+09:00").toInstant().toEpochMilli()
    private var now = t0
    private val logs = ArrayList<String>()
    private val fetcher = FakeFetcher()
    // The TemporaryFolder rule exists only once a test starts, so these are made lazily.
    private val dir by lazy { tmp.newFolder("store") }
    private val store by lazy { CalendarUrlStore(dir) }
    private val sync by lazy { CalendarSync(store, fetcher, { now }, { tokyo }, { logs.add(it) }, { }) }

    private fun u(n: Int) = base + n.toString().padStart(20, '0') + "/basic.ics"
    private fun ev(title: String, s: String, e: String) = CalendarEvent(title, OffsetDateTime.parse(s).toInstant().toEpochMilli(), OffsetDateTime.parse(e).toInstant().toEpochMilli(), false)
    private val a = ev("A", "2027-01-04T10:00+09:00", "2027-01-04T11:00+09:00")
    private val b = ev("B", "2027-01-04T12:00+09:00", "2027-01-04T13:00+09:00")
    private val mid = ev("中", "2027-01-04T11:00+09:00", "2027-01-04T12:00+09:00")

    private class FakeFetcher : CalendarFetcher {
        val ok = HashMap<String, List<CalendarEvent>>()
        val fail = HashMap<String, Exception>()
        val seen = ArrayList<Validators?>()
        var notModified = false
        override fun fetch(url: String, validators: Validators?, parse: (Reader) -> List<CalendarEvent>): Fetched? {
            seen.add(validators)
            fail[url]?.let { throw it }
            if (notModified && validators != null) return null
            return Fetched(ok[url].orEmpty(), Validators("\"v1\"", null))
        }
    }

    @Test fun notModifiedKeepsEventsAndRefreshesExpiry() {
        fetcher.ok[u(1)] = listOf(a)
        sync.setUrls(listOf(u(1)))
        sync.syncOnce()
        now = t0 + 2 * hour
        fetcher.notModified = true
        assertFalse(sync.syncOnce())
        assertEquals(listOf(a), sync.snapshot(t0 + 3 * hour + 1).events)
        assertEquals(ScheduleSnapshot(ScheduleState.ERROR), sync.snapshot(t0 + 5 * hour + 1))
    }

    @Test fun validatorsSentOnlyWithinSameDay() {
        fetcher.ok[u(1)] = listOf(a)
        sync.setUrls(listOf(u(1)))
        sync.syncOnce()
        assertNull(fetcher.seen.last())
        now = t0 + hour
        sync.syncOnce()
        assertNotNull(fetcher.seen.last())
        now = t0 + 24 * hour
        sync.syncOnce()
        assertNull(fetcher.seen.last())
    }

    @Test fun failureBeforeAnySuccessIsError() {
        fetcher.fail[u(1)] = IOException("dns")
        sync.setUrls(listOf(u(1)))
        assertTrue(sync.syncOnce())
        assertEquals(ScheduleSnapshot(ScheduleState.ERROR), sync.snapshot(now))
    }

    @Test fun exactlyThreeHoursIsExpired() {
        fetcher.ok[u(1)] = listOf(a)
        sync.setUrls(listOf(u(1)))
        sync.syncOnce()
        assertEquals(ScheduleSnapshot(ScheduleState.ERROR), sync.snapshot(t0 + 3 * hour))
    }

    @Test fun frameVisibleRules() {
        fun vis(state: ScheduleState, vararg es: CalendarEvent) = ScheduleSnapshot(state, es.toList()).frameVisible(t0, tokyo)
        assertFalse(ScheduleSnapshot.NONE.frameVisible(t0, tokyo))
        assertTrue(ScheduleSnapshot(ScheduleState.ERROR).frameVisible(t0, tokyo))
        assertFalse(vis(ScheduleState.OK))
        assertFalse(vis(ScheduleState.OK, ev("済", "2027-01-04T07:00+09:00", "2027-01-04T08:00+09:00")))
        assertFalse(vis(ScheduleState.OK, ev("明後日", "2027-01-06T10:00+09:00", "2027-01-06T11:00+09:00")))
        assertTrue(vis(ScheduleState.OK, ev("明日夜", "2027-01-05T23:50+09:00", "2027-01-06T00:10+09:00")))
        assertTrue(vis(ScheduleState.OK, ev("進行", "2027-01-04T08:30+09:00", "2027-01-04T10:00+09:00")))
        assertTrue(vis(ScheduleState.OK, ev("零", "2027-01-04T12:00+09:00", "2027-01-04T12:00+09:00")))
        assertFalse(vis(ScheduleState.OK, ev("明後日0時", "2027-01-06T00:00+09:00", "2027-01-06T01:00+09:00")))
        assertTrue(vis(ScheduleState.OK, ev("明日終日", "2027-01-05T00:00+09:00", "2027-01-06T00:00+09:00").copy(allDay = true)))
    }

    @Test fun takeIncomingReadsOnceThenDeletes() {
        assertNull(store.takeIncoming())
        File(dir, "incoming.txt").writeText("${u(1)}\n${u(2)}")
        assertEquals("${u(1)}\n${u(2)}", store.takeIncoming())
        assertFalse(File(dir, "incoming.txt").exists())
        assertNull(store.takeIncoming())
    }

    @Test fun emptyIncomingFileIsEmptyStringNotNull() {
        File(dir, "incoming.txt").writeText("")
        assertEquals("", store.takeIncoming())
        assertFalse(File(dir, "incoming.txt").exists())
    }

    @Test fun incomingOverFourKilobytesIsRejectedAndDeleted() {
        File(dir, "incoming.txt").writeText(" ".repeat(4096))
        assertEquals(" ".repeat(4096), store.takeIncoming())
        File(dir, "incoming.txt").writeText(u(1) + "\n" + "x".repeat(4097))
        val r = store.takeIncoming()
        assertNotNull(r)
        assertNull(CalendarFeed.parseUrls(r!!))
        assertFalse(r.contains(u(1)))
        assertFalse(File(dir, "incoming.txt").exists())
    }

    @Test fun clearAlsoRemovesIncoming() {
        File(dir, "incoming.txt").writeText(u(1))
        store.clear()
        assertFalse(File(dir, "incoming.txt").exists())
    }

    @Test fun noneUntilRegisteredThenOkWithTimeOrderedMerge() {
        sync.setUrls(emptyList())
        sync.syncOnce()
        assertEquals(ScheduleState.NONE, sync.snapshot(now).state)
        fetcher.ok[u(1)] = listOf(b)
        fetcher.ok[u(2)] = listOf(mid, a)
        sync.setUrls(listOf(u(1), u(2)))
        assertFalse(sync.syncOnce())
        assertEquals(ScheduleSnapshot(ScheduleState.OK, listOf(a, mid, b)), sync.snapshot(now))
    }

    @Test fun oneFailingCalendarKeepsItsPreviousEvents() {
        fetcher.ok[u(1)] = listOf(a)
        fetcher.ok[u(2)] = listOf(b)
        sync.setUrls(listOf(u(1), u(2)))
        sync.syncOnce()
        now += 5 * 60_000L
        fetcher.fail[u(2)] = IOException("status 500")
        assertTrue(sync.syncOnce())
        assertEquals(listOf(a, b), sync.snapshot(now).events)
    }

    @Test fun eachCalendarExpiresThreeHoursAfterItsLastSuccess() {
        fetcher.ok[u(1)] = listOf(a)
        fetcher.ok[u(2)] = listOf(b)
        sync.setUrls(listOf(u(1), u(2)))
        sync.syncOnce()
        now = t0 + 3 * hour - 1
        assertEquals(listOf(a, b), sync.snapshot(now).events)
        now = t0 + 2 * hour
        fetcher.fail[u(1)] = IOException("timeout")
        sync.syncOnce()
        now = t0 + 3 * hour + 1
        assertEquals(ScheduleSnapshot(ScheduleState.OK, listOf(b)), sync.snapshot(now))
        fetcher.fail[u(2)] = IOException("timeout")
        sync.syncOnce()
        now = t0 + 5 * hour + 2
        assertEquals(ScheduleSnapshot(ScheduleState.ERROR), sync.snapshot(now))
    }

    @Test fun setUrlsEmptyRemovesSavedUrlsAndEvents() {
        fetcher.ok[u(1)] = listOf(a)
        sync.setUrls(listOf(u(1), u(2)))
        assertEquals(listOf(u(1), u(2)), store.load())
        sync.syncOnce()
        assertEquals(ScheduleState.OK, sync.snapshot(now).state)
        sync.setUrls(emptyList())
        assertEquals(ScheduleSnapshot(ScheduleState.NONE), sync.snapshot(now))
        assertEquals(emptyList<String>(), store.load())
        assertEquals(emptyList<String>(), dir.list()!!.toList())
    }

    @Test fun logHasNoUrlOrTitle() {
        fetcher.fail[u(1)] = IOException("cannot reach " + u(1))
        fetcher.ok[u(2)] = listOf(ev("秘密の予定", "2027-01-04T10:00+09:00", "2027-01-04T11:00+09:00"))
        sync.setUrls(listOf(u(1), u(2)))
        assertTrue(sync.syncOnce()); assertTrue(logs.isNotEmpty())
        logs.forEach { line -> listOf("calendar.google", "private-", "00000000000000000001", "秘密").forEach { assertFalse(line, line.contains(it)) } }
    }

    @Test fun snapshotStringHidesTitleAndJsonIsSafe() {
        val title = "a\u2028b\u2029\"q\" \\ 題"
        val s = ScheduleSnapshot(ScheduleState.OK, listOf(CalendarEvent(title, 1000L, 2000L, true)))
        assertFalse(s.toString().contains("題"))
        val json = s.toJson()
        assertFalse(json.contains('\u2028') || json.contains('\u2029'))
        val obj = JSONObject(json)
        assertEquals("ok", obj.getString("state"))
        val e = obj.getJSONArray("events").getJSONObject(0)
        assertEquals(title, e.getString("title"))
        assertEquals(1000L, e.getLong("start"))
        assertEquals(2000L, e.getLong("end"))
        assertTrue(e.getBoolean("allDay"))
    }

    @Test fun intervalRetryAndExpiryConstants() {
        assertEquals(15L * 60_000, CalendarSync.INTERVAL_MS)
        assertEquals(5L * 60_000, CalendarSync.RETRY_MS)
        assertEquals(3L * 60 * 60_000, CalendarSync.EXPIRY_MS)
    }
}
