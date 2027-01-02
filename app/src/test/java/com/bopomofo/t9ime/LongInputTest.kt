package com.bopomofo.t9ime

import com.bopomofo.t9ime.engine.KeyMapping
import com.bopomofo.t9ime.engine.UserDictionaryManager
import com.bopomofo.t9ime.engine.ZhuyinT9Engine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/** 九鍵連打很長的句子：候選不可消失，也不可丟掉按鍵。 */
class LongInputTest {
    private lateinit var e: ZhuyinT9Engine
    private val long = "ㄨㄛㄐㄧㄣㄊㄧㄢㄨㄢㄕㄤㄧㄠㄑㄩㄔㄈㄢ"
    private val veryLong = long + "ㄖㄢㄏㄡㄏㄨㄟㄐㄧㄚㄎㄢㄉㄧㄢㄕ"

    @Before fun setUp() {
        UserDictionaryManager.getInstance(null).clearDictionary()
        e = ZhuyinT9Engine(null)
        e.loadDictionaryForTest()
        e.loadBigramModelForTest(File("src/main/assets/bigram_core.bin"))
    }

    private fun keys(z: String) = KeyMapping.getSequence(z, ignoreTones = true)

    @Test fun candidatesNeverDisappearWhileTyping() {
        for ((i, k) in keys(veryLong).withIndex()) {
            val c = e.pressKey(k)
            assertTrue("第 ${i + 1} 鍵沒有候選", c.isNotEmpty())
        }
    }

    @Test fun wholeSentenceIsStillFirstPast16Keys() {
        for (k in keys(long)) e.pressKey(k)
        assertTrue(keys(long).size > 16)
        // 「要去」與「有趣」按鍵完全相同，哪個在前是排序偏好；這裡要確認的是整句 9 個字都在、沒有掉鍵
        val top = e.getCandidates().first()
        assertEquals(0, top.consumedKeys)
        assertTrue(top.word, top.word.length == 9 && top.word.startsWith("我今天晚上") && top.word.endsWith("吃飯"))
    }

    /** 每鍵耗時量測（設 LONGKEY_BENCH=1 才跑）：印出 10～30 鍵每一鍵的中位數與最大值 */
    @Test fun perKeyLatency() {
        org.junit.Assume.assumeTrue(System.getenv("LONGKEY_BENCH") == "1")
        val seqs = listOf(veryLong, "ㄕㄧㄕㄧㄕㄧㄧㄧㄕㄨㄧㄕㄧㄕㄧㄕㄨㄧㄕㄧㄕㄧㄕㄨㄧㄕㄧㄕㄨㄧ", "ㄇㄧㄥㄊㄧㄢㄗㄠㄕㄤㄨㄛㄇㄣㄧㄑㄧㄑㄩㄍㄨㄥㄙㄎㄞㄏㄨㄟㄊㄠㄌㄨㄣ").map { keys(it) }
        val t = HashMap<Int, MutableList<Double>>()
        repeat(25) { round ->
            for (s in seqs) {
                e.clear()
                for ((i, k) in s.withIndex()) {
                    val a = System.nanoTime(); e.pressKey(k); val ms = (System.nanoTime() - a) / 1e6
                    if (round >= 5) t.getOrPut(i + 1) { ArrayList() }.add(ms)
                }
            }
        }
        for (n in 10..36) t[n]?.sorted()?.let { println("LONGKEY %d 鍵 中位 %.2fms p95 %.2fms".format(n, it[it.size / 2], it[it.size * 95 / 100])) }
    }
}
