package jp.nuits.echomuse.service

import com.google.gson.Gson
import com.google.gson.JsonObject
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DeviceStatsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private var clock = 0L

    private fun reader(root: File = tmp.newFolder(), mem: () -> Pair<Long, Long>? = { null }) =
        DeviceStatsReader(root, mem, { null }, { clock })

    private fun File.stat(line: String) {
        File(this, "proc").mkdirs()
        File(this, "proc/stat").writeText("$line\ncpu0 1 1 1 1 1 1 1 1\n")
    }

    private fun File.zone(n: Int, type: String, temp: String) {
        val d = File(this, "sys/class/thermal/thermal_zone$n")
        d.mkdirs()
        File(d, "type").writeText("$type\n")
        File(d, "temp").writeText("$temp\n")
    }

    private fun DeviceStatsReader.obj(): JsonObject = Gson().fromJson(json(), JsonObject::class.java)

    @Test fun shortOrNonNumericStatLineIsUnavailable() {
        for (line in listOf("cpu  1 2 3 4 5 6 7", "cpu  1 2 x 4 5 6 7 8")) {
            val root = tmp.newFolder()
            root.stat(line)
            assertEquals("unavailable", reader(root).obj().get("cpuState").asString)
        }
    }

    @Test fun columnsAfterTheEighthAreNotCounted() {
        val root = tmp.newFolder()
        val r = reader(root)
        root.stat("cpu  0 0 0 100 0 0 0 0 0 0")
        r.json()
        clock = 1000
        // guest grows by a lot; only the 8 values count: busy 100, idle 100
        root.stat("cpu  100 0 0 200 0 0 0 0 9999 9999")
        assertEquals(50, r.obj().get("cpu").asInt)
    }

    @Test fun halfRoundsUp() {
        val root = tmp.newFolder()
        val r = reader(root)
        root.stat("cpu  0 0 0 0 0 0 0 0")
        r.json()
        clock = 1000
        root.stat("cpu  1 0 0 199 0 0 0 0")
        assertEquals(1, r.obj().get("cpu").asInt)
    }

    @Test fun anyNegativeDifferenceIsWarming() {
        for (i in 0 until 8) {
            val root = tmp.newFolder()
            val r = reader(root)
            val base = LongArray(8) { 1000 }
            root.stat("cpu  " + base.joinToString(" "))
            clock = 0
            r.json()
            val next = LongArray(8) { 5000 }
            next[i] = 900
            root.stat("cpu  " + next.joinToString(" "))
            clock = 1000
            assertEquals("field $i", "warming", r.obj().get("cpuState").asString)
        }
    }

    @Test fun onlyExactMtktscpuTypeCounts() {
        val root = tmp.newFolder()
        root.zone(0, "mtktscpu_x", "70000")
        root.zone(1, "mtktscpu", "50000")
        assertEquals(50.0, reader(root).obj().get("cpuTemp").asDouble, 0.001)
    }

    @Test fun rememberedZoneIsTheOnlyOneReadAfterwards() {
        val root = tmp.newFolder()
        root.zone(0, "mtktscpu", "50000")
        root.zone(1, "skin_virtual", "30000")
        val r = reader(root)
        assertEquals(50.0, r.obj().get("cpuTemp").asDouble, 0.001)
        // A second zone with the same type appears, and the type file of the first changes. Neither matters.
        root.zone(2, "mtktscpu", "90000")
        File(root, "sys/class/thermal/thermal_zone0/type").writeText("other\n")
        File(root, "sys/class/thermal/thermal_zone0/temp").writeText("51000\n")
        assertEquals(51.0, r.obj().get("cpuTemp").asDouble, 0.001)
    }

    @Test fun throwingMemoryOnlyNullsItsOwnItem() {
        val r = reader(mem = { throw IllegalStateException("x") })
        val o = r.obj()
        assertTrue(o.get("memFree").isJsonNull)
        assertTrue(o.get("memTotal").isJsonNull)
    }

    @Test fun bridgeExposesOnlyStats() {
        val methods = StatsBridge::class.java.declaredMethods.filter {
            it.isAnnotationPresent(android.webkit.JavascriptInterface::class.java)
        }
        assertEquals(listOf("stats"), methods.map { it.name })
        assertEquals(0, methods[0].parameterCount)
    }

    @Test fun onlyBundledPagesAreAllowed() {
        assertTrue(isAppPage("file:///android_asset/tm-tama-friends/index.html"))
        assertFalse(isAppPage("https://example.com/"))
        assertFalse(isAppPage("file:///sdcard/x.html"))
        assertFalse(isAppPage(null))
    }
}
