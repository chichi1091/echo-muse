package jp.nuits.echomuse.audio

import jp.nuits.muse.rtc.Pcm16To24
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import java.lang.reflect.InvocationTargetException

// AC-1: FastPcm16To24 の出力が SDK の Pcm16To24 と全バイト一致する。
// 実装は reflection で呼ぶ(実装前でもこのファイルがコンパイルできるように)。
class FastPcm16To24AcceptanceTest {

    private fun newFast(): Any =
        Class.forName("jp.nuits.echomuse.audio.FastPcm16To24").getDeclaredConstructor().newInstance()

    private fun feedFast(fast: Any, pcm: ByteArray): ByteArray = try {
        fast.javaClass.getMethod("feed", ByteArray::class.java).invoke(fast, pcm) as ByteArray
    } catch (e: InvocationTargetException) {
        throw e.targetException
    }

    private fun concat(parts: List<ByteArray>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        parts.forEach { out.write(it) }
        return out.toByteArray()
    }

    private fun noise(samples: Int, seed: Long): ByteArray {
        val out = ByteArray(samples * 2)
        java.util.Random(seed).nextBytes(out)
        return out
    }

    private fun pcm16(samples: IntArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            out[2 * i] = (samples[i] and 0xFF).toByte()
            out[2 * i + 1] = ((samples[i] shr 8) and 0xFF).toByte()
        }
        return out
    }

    // sizes をくり返して data を区切る(偶数バイトの data と偶数の sizes だけを使う)
    private fun splitBy(data: ByteArray, sizes: IntArray): List<ByteArray> {
        val chunks = mutableListOf<ByteArray>()
        var pos = 0
        var k = 0
        while (pos < data.size) {
            val n = minOf(sizes[k % sizes.size], data.size - pos)
            chunks.add(data.copyOfRange(pos, pos + n))
            pos += n
            k++
        }
        return chunks
    }

    private fun assertSameAsSdk(label: String, chunks: List<ByteArray>) {
        val sdk = Pcm16To24()
        val expected = concat(chunks.map { sdk.feed(it) })
        val fast = newFast()
        val actual = concat(chunks.map { feedFast(fast, it) })
        assertEquals("$label: length", expected.size, actual.size)
        assertArrayEquals(label, expected, actual)
    }

    // 1-a: 雑音・矩形波(±最大振幅)・無音を 1 回の feed で
    @Test
    fun AC1_1a_noise_square_silence_match_sdk() {
        val square = pcm16(IntArray(4000) { if ((it / 20) % 2 == 0) 32767 else -32768 })
        assertSameAsSdk("noise", listOf(noise(4000, 1L)))
        assertSameAsSdk("square", listOf(square))
        assertSameAsSdk("silence", listOf(ByteArray(8000)))
    }

    // 1-b: 不揃いな区切り(偶数バイト)と 1 サンプルずつの feed
    @Test
    fun AC1_1b_uneven_chunks_and_single_samples_match_sdk() {
        assertSameAsSdk("uneven", splitBy(noise(5000, 2L), intArrayOf(2, 6, 190, 192, 194, 666)))
        assertSameAsSdk("one-sample", splitBy(noise(2000, 3L), intArrayOf(2)))
    }

    // 1-c: 60 秒以上(16kHz 16bit)を 320 バイト区切りで連続 feed
    @Test
    fun AC1_1c_sixty_seconds_continuous_match_sdk() {
        assertSameAsSdk("60s", splitBy(noise(960_000, 4L), intArrayOf(320)))
    }

    // 1-d: 空の入力は空を返し、SDK と一致する
    @Test
    fun AC1_1d_empty_input_returns_empty() {
        val actual = feedFast(newFast(), ByteArray(0))
        assertEquals(0, actual.size)
        assertArrayEquals(Pcm16To24().feed(ByteArray(0)), actual)
    }

    // 1-e: 奇数バイトは IllegalArgumentException。拒否の後も状態は変わらない
    @Test
    fun AC1_1e_odd_bytes_rejected_without_state_change() {
        val even = noise(500, 5L)
        for (odd in listOf(ByteArray(1) { 1 }, ByteArray(3) { 2 })) {
            val fast = newFast()
            try {
                feedFast(fast, odd)
                fail("odd byte input was accepted: size=${odd.size}")
            } catch (e: IllegalArgumentException) {
                // 期待どおり
            }
            val after = feedFast(fast, even)
            assertArrayEquals("after rejected size=${odd.size}", Pcm16To24().feed(even), after)
        }
    }

    // 1-f: 64KB 以上の大きな入力を 1 回で feed
    @Test
    fun AC1_1f_large_single_feed_matches_sdk() {
        assertSameAsSdk("large", listOf(noise(50_000, 6L)))
    }
}
