package jp.nuits.echomuse.service

import com.google.gson.Gson
import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.InvocationTargetException
import kotlin.jvm.functions.Function0

// AC-1: DeviceStatsReader.json() の CPU の計算。
// AC-2: メモリ・ディスク・温度の値と、例外の隔離。
// 実装は reflection で呼ぶ(実装前でもこのファイルがコンパイルできるように)。
// 実装がないときは "FEATURE_MISSING" を含むメッセージで失敗する。
// 実行: ./gradlew :app:testDebugUnitTest --tests '*DeviceStatsAcceptanceTest.ac1*'(AC-2 は ac2*)
class DeviceStatsAcceptanceTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class Clock {
        var t: Long = 0L
    }

    private fun missing(what: String): Nothing =
        throw AssertionError("FEATURE_MISSING: $what がまだない")

    private fun newReader(root: File, mem: () -> Pair<Long, Long>?, disk: () -> Pair<Long, Long>?, clock: Clock): Any {
        val cls = try {
            Class.forName("jp.nuits.echomuse.service.DeviceStatsReader")
        } catch (e: ClassNotFoundException) {
            missing("DeviceStatsReader")
        }
        val ctor = try {
            cls.getConstructor(File::class.java, Function0::class.java, Function0::class.java, Function0::class.java)
        } catch (e: NoSuchMethodException) {
            missing("DeviceStatsReader(File, 3 つの関数) のコンストラクタ")
        }
        val now: () -> Long = { clock.t }
        return ctor.newInstance(root, mem, disk, now)
    }

    private fun json(reader: Any): JsonObject {
        val m = try {
            reader.javaClass.getMethod("json")
        } catch (e: NoSuchMethodException) {
            missing("json()")
        }
        val s = try {
            m.invoke(reader) as String
        } catch (e: InvocationTargetException) {
            throw AssertionError("json() が例外を投げた: ${e.targetException}")
        }
        return Gson().fromJson(s, JsonObject::class.java)
    }

    private fun JsonObject.str(k: String): String? =
        get(k)?.takeIf { !it.isJsonNull }?.asString

    private fun JsonObject.num(k: String): Double? {
        val v = get(k) ?: return null
        if (v.isJsonNull) return null
        require(v.isJsonPrimitive && v.asJsonPrimitive.isNumber) { "$k が数値でない: $v" }
        return v.asDouble
    }

    private fun expectNum(obj: JsonObject, k: String, want: Double?) {
        val got = obj.num(k)
        if (want == null) {
            assertTrue("$k は null のはず(実際 $got)", got == null)
        } else {
            assertTrue("$k は $want のはず(実際 $got)", got != null && Math.abs(got - want) <= 0.001)
        }
    }

    private fun expectCpu(obj: JsonObject, state: String, cpu: Double?, msg: String) {
        assertEquals("$msg: cpuState", state, obj.str("cpuState"))
        expectNum(obj, "cpu", cpu)
    }

    // root/proc/stat を書く。line が null なら削除する。実機と同じく cpu0・cpu1・intr の行を続ける。
    private fun procStat(root: File, line: String?) {
        val f = File(root, "proc/stat")
        if (line == null) {
            f.delete()
            return
        }
        f.parentFile.mkdirs()
        f.writeText("$line\ncpu0 100 0 0 100 0 0 0 0\ncpu1 100 0 0 100 0 0 0 0\nintr 12345 1 2\n")
    }

    // root/sys/class/thermal/thermal_zone<n>/ に type と temp を書く。末尾に改行を付ける。
    private fun zone(root: File, n: Int, type: String, temp: String) {
        val d = File(root, "sys/class/thermal/thermal_zone$n")
        d.mkdirs()
        File(d, "type").writeText("$type\n")
        File(d, "temp").writeText("$temp\n")
    }

    // 1 つの読み取り器と、その root と時計。reader は状態(前回の CPU 値)を持つ。
    private inner class Sys(
        name: String,
        mem: () -> Pair<Long, Long>? = { null },
        disk: () -> Pair<Long, Long>? = { null },
    ) {
        val root: File = tmp.newFolder(name)
        val clock = Clock()
        val reader: Any = newReader(root, mem, disk, clock)

        // /proc/stat を line にして at の時刻に json() を呼ぶ
        fun stat(line: String?, at: Long): JsonObject {
            procStat(root, line)
            clock.t = at
            return json(reader)
        }

        fun read(at: Long = clock.t): JsonObject {
            clock.t = at
            return json(reader)
        }
    }

    private fun snapshot(root: File): Set<String> =
        root.walkTopDown().map { f ->
            val rel = f.relativeTo(root).path
            if (f.isFile) "$rel=${f.readText()}" else "$rel/"
        }.toSortedSet()

    // ---- AC-1: CPU ----
    @Test
    fun ac1_cpu_matches_plan() {
        val s1 = "cpu  1000 0 1000 7000 1000 0 0 0"
        val s2 = "cpu  1200 0 1100 7500 1200 50 50 0"
        val s2b = "cpu  1150 0 1300 7600 1300 60 60 0"
        val s3 = "cpu  1250 0 1400 7800 1400 70 70 0"

        // 1-1 初回は warming(前回の値がない)
        val a = Sys("cpu-first")
        expectCpu(a.stat(s1, 0), "warming", null, "1-1")

        // 1-2 2秒後は ok。iowait と irq・softirq を含めて 36
        val b = Sys("cpu-2s")
        b.stat(s1, 0)
        expectCpu(b.stat(s2, 2000), "ok", 36.0, "1-2")

        // 1-3a 5秒ちょうどは有効
        val c = Sys("cpu-5s")
        c.stat(s1, 0)
        expectCpu(c.stat(s2, 5000), "ok", 36.0, "1-3a")

        // 1-3b 5001ms は warming。その回の値が次の基準になる(S3 は S2 との差で 44)
        val d = Sys("cpu-5001")
        d.stat(s1, 0)
        expectCpu(d.stat(s2, 5001), "warming", null, "1-3b")
        expectCpu(d.stat(s3, 7001), "ok", 44.0, "1-3b 次の回")

        // 1-4a 差が0(同じ値)は warming
        val e = Sys("cpu-same")
        e.stat(s1, 0)
        expectCpu(e.stat(s1, 2000), "warming", null, "1-4a")

        // 1-4b user だけ減る(合計差は正)は warming。次の回は S2b→S3 で 42
        val f = Sys("cpu-user-down")
        f.stat(s2, 0)
        expectCpu(f.stat(s2b, 2000), "warming", null, "1-4b")
        expectCpu(f.stat(s3, 4000), "ok", 42.0, "1-4b 次の回")

        // 1-4c 時間が戻る(nowMs が前回以下)は warming。次の回は S2→S3 で 44
        val g = Sys("cpu-time-back")
        g.stat(s1, 5000)
        expectCpu(g.stat(s2, 4000), "warming", null, "1-4c")
        expectCpu(g.stat(s3, 6000), "ok", 44.0, "1-4c 次の回")

        // 1-5 読めない → unavailable。前回の値は捨てる(S2 @4000 は warming。捨てないと ok・36 になる)
        val h = Sys("cpu-unavailable")
        h.stat(s1, 0)
        expectCpu(h.stat(null, 2000), "unavailable", null, "1-5 読めない")
        expectCpu(h.stat(s2, 4000), "warming", null, "1-5 復帰")
        expectCpu(h.stat(s3, 6000), "ok", 44.0, "1-5 次の回")
    }

    // ---- AC-2: メモリ・ディスク・温度・例外 ----
    @Test
    fun ac2_memory_disk_temperature_and_errors() {
        val mem = Pair(297795584L, 1021313024L)
        val disk = Pair(3115000000L, 4000000000L)

        // 2-1 正常。数値は数値のまま(文字列でない)
        val a = Sys("mem-ok", { mem }, { disk })
        zone(a.root, 0, "mtktscpu", "59800")
        zone(a.root, 1, "skin_virtual", "38300")
        val ja = a.read(0)
        expectNum(ja, "memFree", 297795584.0)
        expectNum(ja, "memTotal", 1021313024.0)
        expectNum(ja, "diskFree", 3115000000.0)
        expectNum(ja, "diskTotal", 4000000000.0)
        expectNum(ja, "cpuTemp", 59.8)
        expectNum(ja, "skinTemp", 38.3)

        // 2-1b Pair の値をそのまま出す(free > total、total = 0 も含む)
        val b = Sys("mem-raw", { Pair(2000L, 1000L) }, { Pair(0L, 0L) })
        val jb = b.read(0)
        expectNum(jb, "memFree", 2000.0)
        expectNum(jb, "memTotal", 1000.0)
        expectNum(jb, "diskFree", 0.0)
        expectNum(jb, "diskTotal", 0.0)

        // 2-2a memory が例外。json() は例外を投げず、disk は値どおり
        val c = Sys("mem-throw", { throw IllegalStateException("boom") }, { disk })
        zone(c.root, 0, "mtktscpu", "59800")
        val jc = c.read(0)
        expectNum(jc, "memFree", null)
        expectNum(jc, "memTotal", null)
        expectNum(jc, "diskFree", 3115000000.0)
        expectNum(jc, "diskTotal", 4000000000.0)

        // 2-2b disk が null。memory は値どおり
        val d = Sys("disk-null", { mem }, { null })
        val jd = d.read(0)
        expectNum(jd, "diskFree", null)
        expectNum(jd, "diskTotal", null)
        expectNum(jd, "memFree", 297795584.0)
        expectNum(jd, "memTotal", 1021313024.0)

        // 2-2c 温度の内容が壊れている。cpuTemp だけ null。CPU は ok・36 のまま
        val e = Sys("temp-garbage")
        zone(e.root, 0, "mtktscpu", "abc")
        zone(e.root, 1, "skin_virtual", "38300")
        e.stat("cpu  1000 0 1000 7000 1000 0 0 0", 0)
        val je = e.stat("cpu  1200 0 1100 7500 1200 50 50 0", 2000)
        expectNum(je, "cpuTemp", null)
        expectNum(je, "skinTemp", 38.3)
        assertEquals("2-2c cpuState", "ok", je.get("cpuState").asString)
        expectNum(je, "cpu", 36.0)

        // 2-3a 温度の境界。0 と -1000 と 150001 は null、1000 は 1.0、150000 は 150.0。両方の zone に同じ値を入れる
        val bounds = listOf("0" to null, "1000" to 1.0, "150000" to 150.0, "150001" to null, "-1000" to null)
        bounds.forEachIndexed { i, (raw, want) ->
            val s = Sys("temp-bound-$i")
            zone(s.root, 0, "mtktscpu", raw)
            zone(s.root, 1, "skin_virtual", raw)
            val j = s.read(0)
            expectNum(j, "cpuTemp", want)
            expectNum(j, "skinTemp", want)
        }

        // 2-3b zone がないときは null。次の回に現れた zone を見つける
        val f = Sys("temp-search")
        expectNum(f.read(0), "cpuTemp", null)
        zone(f.root, 2, "mtktscpu", "50000")
        expectNum(f.read(2000), "cpuTemp", 50.0)

        // 2-4 読み取り専用。json() の前後で root 配下のファイルが変わらない
        val g = Sys("readonly", { mem }, { disk })
        zone(g.root, 0, "mtktscpu", "59800")
        g.stat("cpu  1000 0 1000 7000 1000 0 0 0", 0)
        val before = snapshot(g.root)
        g.read(2000)
        g.read(4000)
        assertEquals("2-4 root が変わった", before, snapshot(g.root))
    }
}
