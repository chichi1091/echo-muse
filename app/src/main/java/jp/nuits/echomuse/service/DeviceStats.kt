package jp.nuits.echomuse.service

import android.app.ActivityManager
import android.content.Context
import android.os.StatFs
import android.os.SystemClock
import android.webkit.JavascriptInterface
import java.io.File

/**
 * Reads CPU load, memory, disk and temperatures for the TM Tama Friends page.
 * Read-only. [root] is "/" on a device. Pairs are (free bytes, total bytes).
 * Any item that cannot be read is null; nothing here throws or logs values.
 */
class DeviceStatsReader(
    private val root: File,
    private val memory: () -> Pair<Long, Long>?,
    private val disk: () -> Pair<Long, Long>?,
    private val nowMs: () -> Long,
) {
    private var prevCpu: LongArray? = null
    private var prevAtMs = 0L
    private var cpuZone: File? = null
    private var skinZone: File? = null

    @Synchronized
    fun json(): String {
        val (state, cpu) = readCpu()
        val mem = safe(memory)
        val dsk = safe(disk)
        findZones()
        return buildString {
            append("{\"cpuState\":\"").append(state).append('"')
            append(",\"cpu\":").append(cpu ?: "null")
            append(",\"memFree\":").append(mem?.first ?: "null")
            append(",\"memTotal\":").append(mem?.second ?: "null")
            append(",\"diskFree\":").append(dsk?.first ?: "null")
            append(",\"diskTotal\":").append(dsk?.second ?: "null")
            append(",\"cpuTemp\":").append(temp(cpuZone) ?: "null")
            append(",\"skinTemp\":").append(temp(skinZone) ?: "null")
            append('}')
        }
    }

    private fun safe(f: () -> Pair<Long, Long>?): Pair<Long, Long>? =
        try { f() } catch (_: Exception) { null }

    // Returns (cpuState, percent). The current sample always becomes the next baseline.
    private fun readCpu(): Pair<String, Int?> {
        val cur = try { parseStat() } catch (_: Exception) { null }
        val at = nowMs()
        if (cur == null) {
            prevCpu = null
            return "unavailable" to null
        }
        val prev = prevCpu
        val prevAt = prevAtMs
        prevCpu = cur
        prevAtMs = at
        if (prev == null || at <= prevAt || at - prevAt > MAX_GAP_MS) return "warming" to null
        var total = 0L
        for (i in 0 until FIELDS) {
            val d = cur[i] - prev[i]
            if (d < 0) return "warming" to null
            total += d
        }
        val idle = (cur[3] - prev[3]) + (cur[4] - prev[4])
        if (total <= 0L) return "warming" to null
        val pct = Math.round(100.0 * (total - idle) / total).toInt().coerceIn(0, 100)
        return "ok" to pct
    }

    // user nice system idle iowait irq softirq steal; later columns (guest) are not counted.
    private fun parseStat(): LongArray? {
        val line = File(root, "proc/stat").useLines { lines -> lines.firstOrNull { it.startsWith("cpu ") } }
            ?: return null
        val parts = line.trim().split(Regex("\\s+"))
        if (parts.size < FIELDS + 1) return null
        return LongArray(FIELDS) { parts[it + 1].toLongOrNull() ?: return null }
    }

    private fun findZones() {
        if (cpuZone != null && skinZone != null) return
        val dirs = try {
            File(root, "sys/class/thermal").listFiles { f -> f.name.startsWith("thermal_zone") }
        } catch (_: Exception) { null } ?: return
        for (d in dirs.sortedBy { it.name }) {
            val type = try { File(d, "type").readText().trim() } catch (_: Exception) { continue }
            if (type == "mtktscpu" && cpuZone == null) cpuZone = File(d, "temp")
            if (type == "skin_virtual" && skinZone == null) skinZone = File(d, "temp")
        }
    }

    private fun temp(f: File?): Double? {
        if (f == null) return null
        val milli = try { f.readText().trim().toLongOrNull() } catch (_: Exception) { null } ?: return null
        return if (milli > 0 && milli <= 150_000) milli / 1000.0 else null
    }

    private companion object {
        const val FIELDS = 8
        const val MAX_GAP_MS = 5000L
    }
}

/** The only object the page can call: one read-only method, no arguments. */
class StatsBridge(private val reader: DeviceStatsReader) {
    @JavascriptInterface
    fun stats(): String = reader.json()
}

/** The page is bundled in the app, so nothing else may be opened in the WebView. */
fun isAppPage(url: String?): Boolean = url != null && url.startsWith("file:///android_asset/")

fun deviceStatsReader(context: Context): DeviceStatsReader {
    val app = context.applicationContext
    return DeviceStatsReader(
        root = File("/"),
        memory = {
            val info = ActivityManager.MemoryInfo()
            (app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(info)
            info.availMem to info.totalMem
        },
        disk = {
            val fs = StatFs(app.filesDir.path)
            fs.availableBytes to fs.totalBytes
        },
        nowMs = { SystemClock.elapsedRealtime() },
    )
}
