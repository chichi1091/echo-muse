package jp.nuits.echomuse.service

import android.util.Log
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.Reader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

enum class ScheduleState(val json: String) { NONE("none"), OK("ok"), ERROR("error") }

/** What the screen shows. Holds event text, so its string form is redacted. */
data class ScheduleSnapshot(
    val state: ScheduleState = ScheduleState.NONE,
    val events: List<CalendarEvent> = emptyList(),
) {
    override fun toString(): String = "ScheduleSnapshot(state=$state, events=${events.size})"

    /** `{"state":"none|ok|error","events":[{"title","start","end","allDay"}]}`, times in epoch ms. */
    fun toJson(): String {
        val array = JSONArray()
        if (state == ScheduleState.OK) {
            for (e in events) {
                array.put(JSONObject().put("title", e.title).put("start", e.startMs).put("end", e.endMs).put("allDay", e.allDay))
            }
        }
        // U+2028/2029 end a line in older JavaScript string literals.
        return JSONObject().put("state", state.json).put("events", array).toString()
            .replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
    }

    /**
     * Whether the page will draw its bottom frame, so native notices can step aside. Mirrors the
     * page: an error always shows, otherwise an unfinished event touching today or tomorrow.
     */
    fun frameVisible(nowMs: Long, zone: ZoneId): Boolean = when (state) {
        ScheduleState.NONE -> false
        ScheduleState.ERROR -> true
        ScheduleState.OK -> {
            val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
            val limit = today.plusDays(2).atStartOfDay(zone).toInstant().toEpochMilli()
            events.any { it.startMs < limit && maxOf(it.endMs, it.startMs) > nowMs }
        }
    }

    companion object {
        val NONE = ScheduleSnapshot()
    }
}

/** The registered addresses live only in a private file of the app, next to the SDK token. */
class CalendarUrlStore(private val dir: File) {
    private val file get() = File(dir, "urls.txt")
    private val tmp get() = File(dir, "urls.tmp")
    private val incoming get() = File(dir, "incoming.txt")

    fun load(): List<String> = try {
        CalendarFeed.parseUrls(file.readText()) ?: emptyList()
    } catch (_: Exception) {
        emptyList()
    }

    fun save(urls: List<String>) {
        dir.mkdirs()
        val t = tmp
        t.writeText(urls.joinToString("\n"))
        t.setReadable(false, false)
        t.setWritable(false, false)
        t.setReadable(true, true)
        t.setWritable(true, true)
        Files.move(t.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    fun clear() {
        file.delete()
        tmp.delete()
        incoming.delete()
    }

    /**
     * Text the admin script left in incoming.txt (it cannot travel in a broadcast extra, which
     * dumpsys keeps). Null when there is no file; the file is always removed. Unreadable or
     * oversize input returns [INVALID_INCOMING], which parseUrls rejects, so it never means "remove".
     */
    fun takeIncoming(): String? {
        val f = incoming
        if (!f.exists()) return null
        return try {
            if (f.length() > MAX_INCOMING_BYTES) INVALID_INCOMING else f.readText()
        } catch (_: Exception) {
            INVALID_INCOMING
        } finally {
            f.delete()
        }
    }

    companion object {
        const val MAX_INCOMING_BYTES = 4096L
        const val INVALID_INCOMING = "!"
    }
}

data class Validators(val etag: String?, val lastModified: String?)

class Fetched(val events: List<CalendarEvent>, val validators: Validators?)

fun interface CalendarFetcher {
    /**
     * Downloads [url] and hands the body to [parse]. Returns null when the server says nothing changed
     * (only possible when [validators] were sent). Any other outcome that is not a full 200 throws.
     */
    fun fetch(url: String, validators: Validators?, parse: (Reader) -> List<CalendarEvent>): Fetched?
}

class HttpCalendarFetcher : CalendarFetcher {
    override fun fetch(url: String, validators: Validators?, parse: (Reader) -> List<CalendarEvent>): Fetched? {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            // A redirect could lead anywhere, so it counts as a failure.
            conn.instanceFollowRedirects = false
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            validators?.etag?.let { conn.setRequestProperty("If-None-Match", it) }
            validators?.lastModified?.let { conn.setRequestProperty("If-Modified-Since", it) }
            when (val code = conn.responseCode) {
                HttpURLConnection.HTTP_NOT_MODIFIED -> return if (validators != null) null else throw IOException("status $code")
                HttpURLConnection.HTTP_OK -> Unit
                else -> throw IOException("status $code")
            }
            val stream = LimitedStream(conn.inputStream, MAX_BODY_BYTES, System.nanoTime() + TOTAL_TIMEOUT_NS)
            val events = stream.use { parse(InputStreamReader(it, Charsets.UTF_8)) }
            return Fetched(events, Validators(conn.getHeaderField("ETag"), conn.getHeaderField("Last-Modified")))
        } finally {
            conn.disconnect()
        }
    }

    private class LimitedStream(private val inner: InputStream, private val max: Long, private val deadlineNs: Long) : InputStream() {
        private var total = 0L

        override fun read(): Int {
            val b = ByteArray(1)
            return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (System.nanoTime() > deadlineNs) throw IOException("too slow")
            val n = inner.read(b, off, len)
            if (n > 0) {
                total += n
                if (total > max) throw IOException("too large")
            }
            return n
        }

        override fun close() = inner.close()
    }

    companion object {
        const val TIMEOUT_MS = 30_000
        const val MAX_BODY_BYTES = 10L * 1024 * 1024
        private const val TOTAL_TIMEOUT_NS = 120_000_000_000L
    }
}

/**
 * Keeps the schedule fresh: every 15 minutes (5 after a failure), each calendar on its own, and a
 * calendar is shown for at most 3 hours after its last good download. Downloaded content is kept in
 * memory only. Failures are logged by type alone, since messages can contain the address.
 */
class CalendarSync(
    private val urlStore: CalendarUrlStore,
    private val fetcher: CalendarFetcher = HttpCalendarFetcher(),
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val log: (String) -> Unit = { Log.w(TAG, it) },
    private val onSnapshot: (ScheduleSnapshot) -> Unit,
) {
    private class Entry(val url: String) {
        var events: List<CalendarEvent> = emptyList()
        var lastSuccessMs: Long? = null
        var validators: Validators? = null
        var windowDay: LocalDate? = null
        var attempted = false
    }

    private val lock = Any()
    private val publishLock = Any()
    private var entries: List<Entry> = emptyList()
    private var lastPublished: ScheduleSnapshot? = null
    private val wake = Channel<Unit>(Channel.CONFLATED)
    @Volatile
    private var forced = false
    private var job: Job? = null

    /** Loads the saved addresses and starts the loop on a low-priority thread. */
    @Synchronized
    fun start() {
        if (job?.isActive == true) return
        synchronized(lock) { entries = urlStore.load().map(::Entry) }
        val dispatcher = Executors.newSingleThreadExecutor { r ->
            Thread(r, "calendar-sync").apply { priority = Thread.MIN_PRIORITY; isDaemon = true }
        }.asCoroutineDispatcher()
        job = CoroutineScope(SupervisorJob() + dispatcher).launch { loop() }
    }

    /** See [CalendarUrlStore.takeIncoming]. */
    fun takeIncoming(): String? = urlStore.takeIncoming()

    /** Replaces every registered address; an empty list removes them. [urls] must already be valid. */
    fun setUrls(urls: List<String>) {
        synchronized(lock) {
            if (urls.isEmpty()) urlStore.clear() else urlStore.save(urls)
            val old = entries
            entries = urls.map { url -> old.firstOrNull { it.url == url } ?: Entry(url) }
        }
        publish(nowMs())
        forced = true
        wake.trySend(Unit)
    }

    /** One round of downloads. Returns true if any calendar failed. */
    internal fun syncOnce(): Boolean {
        val list = synchronized(lock) { entries }
        var failed = false
        for (entry in list) {
            val z = zone()
            val today = Instant.ofEpochMilli(nowMs()).atZone(z).toLocalDate()
            val winStart = today.atStartOfDay(z).toInstant().toEpochMilli()
            val winEnd = today.plusDays(WINDOW_DAYS).atStartOfDay(z).toInstant().toEpochMilli()
            // Unchanged content only covers the days it was read for.
            val validators = synchronized(lock) { if (entry.windowDay == today) entry.validators else null }
            try {
                val result = fetcher.fetch(entry.url, validators) { CalendarFeed.parse(it, z, winStart, winEnd) }
                synchronized(lock) {
                    entry.attempted = true
                    entry.lastSuccessMs = nowMs()
                    entry.windowDay = today
                    if (result != null) {
                        entry.events = result.events
                        entry.validators = result.validators
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("calendar fetch failed: ${e.javaClass.simpleName}")
                failed = true
                synchronized(lock) { entry.attempted = true }
            }
        }
        return failed
    }

    internal fun snapshot(now: Long): ScheduleSnapshot = synchronized(lock) {
        if (entries.isEmpty()) return@synchronized ScheduleSnapshot.NONE
        val fresh = entries.filter { e -> e.lastSuccessMs?.let { now - it < EXPIRY_MS } == true }
        if (fresh.isEmpty()) {
            return@synchronized if (entries.any { it.attempted }) ScheduleSnapshot(ScheduleState.ERROR) else ScheduleSnapshot.NONE
        }
        val merged = fresh.flatMap { it.events }
            .sortedWith(compareBy({ it.startMs }, { it.endMs }, { it.title }))
            .take(CalendarFeed.MAX_EVENTS)
        ScheduleSnapshot(ScheduleState.OK, merged)
    }

    /**
     * Compute, compare and notify under one lock, so a result computed earlier can never be delivered
     * after a newer one (setUrls and the loop both publish). Lock order is publishLock then lock, and
     * nothing holding [lock] calls this; onSnapshot only updates a StateFlow and takes no lock of ours.
     */
    private fun publish(now: Long) = synchronized(publishLock) {
        val snap = snapshot(now)
        if (snap != lastPublished) {
            lastPublished = snap
            onSnapshot(snap)
        }
    }

    private suspend fun loop() {
        var nextFetch = 0L
        while (true) {
            var now = nowMs()
            if (forced || now >= nextFetch) {
                forced = false
                val failed = try {
                    syncOnce()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    true
                }
                now = nowMs()
                nextFetch = now + if (failed) RETRY_MS else INTERVAL_MS
            }
            publish(now)
            // Wake again when the oldest download expires, not only at the next fetch.
            val expiry = synchronized(lock) {
                entries.mapNotNull { it.lastSuccessMs }.map { it + EXPIRY_MS }.filter { it > now }.minOrNull()
            }
            val wait = minOf(nextFetch, expiry ?: Long.MAX_VALUE) - now
            withTimeoutOrNull(wait.coerceAtLeast(1_000L)) { wake.receive() }
        }
    }

    companion object {
        private const val TAG = "EchoMuse"
        const val INTERVAL_MS = 15L * 60_000
        const val RETRY_MS = 5L * 60_000
        const val EXPIRY_MS = 3L * 60 * 60_000
        // Today plus three days; the screen shows today and tomorrow, the rest is slack for staleness.
        const val WINDOW_DAYS = 4L
    }
}
