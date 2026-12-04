package com.bopomofo.t9ime

import com.bopomofo.t9ime.engine.KeyMapping
import com.bopomofo.t9ime.engine.UserDictionaryManager
import com.bopomofo.t9ime.engine.ZhuyinT9Engine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 詞庫補強（以現代語料重新估計被舊語料低估的詞頻）：現代常用詞不必靠學習就該排在前面。 */
class ModernWordsRankingTest {
    private lateinit var e: ZhuyinT9Engine

    @Before
    fun setUp() { UserDictionaryManager.getInstance(null).clearDictionary(); e = ZhuyinT9Engine(null); e.loadDictionaryForTest() }

    @Test
    fun handsetIsFirstInFullKeyboardWithTone() {
        assertEquals("手機", e.searchFullZhuyin("ㄕㄡˇㄐㄧ").first().word)
    }

    @Test
    fun handsetBeatsRareHomophonesOnNineKeyWithoutTone() {
        e.clear()
        "ㄕㄡㄐㄧ".forEach { e.pressKey(KeyMapping.getKeyId(it)!!) }
        val words = e.getCandidates().map { it.word }
        val rank = words.indexOf("手機") + 1
        assertTrue("手機 應在前 3 名，實際第 $rank 名：${words.take(6)}", rank in 1..3)
    }

    @Test
    fun weightsOfModernWordsAreNoLongerNearZero() {
        val w = HashMap<String, Int>()
        java.io.File("src/main/assets/dict_tw.txt").forEachLine {
            val p = it.split('\t'); if (p.size >= 3) w[p[0]] = maxOf(w[p[0]] ?: 0, p[2].toIntOrNull() ?: 0)
        }
        for (word in listOf("手機", "社群", "群組", "登入", "網站", "網友", "景點", "物流"))
            assertTrue("$word 的權重不該還是接近 0：${w[word]}", (w[word] ?: 0) >= 1000)
        assertTrue("補強只能調高，不可把常用詞調低", (w["電腦"] ?: 0) >= 77345 && (w["網路"] ?: 0) >= 107919)
    }

    @Test
    fun sisterCharBeatsRareHomophones() {
        // 「姐」曾因單字權重只有 1 排在同音字很後面（姊 7313）；單字權重已改以網頁語料校正
        val full = e.searchFullZhuyin("ㄐㄧㄝˇ").map { it.word }
        assertTrue("姐 應在全鍵盤前 3 名：${full.take(6)}", full.indexOf("姐") in 0..2)
        e.clear()
        "ㄐㄧㄝ".forEach { e.pressKey(KeyMapping.getKeyId(it)!!) }
        var guard = 0
        while (!e.getKeyOnlyPreview().endsWith("ˇ") && guard++ < 6) e.cycleTone()
        val nine = e.getCandidates().map { it.word }
        assertTrue("姐 應在九鍵前 5 名：${nine.take(8)}", nine.indexOf("姐") in 0..4)
    }

    @Test
    fun commonCharsAreNotOutrankedByRareHomophones() {
        val full = e.searchFullZhuyin("ㄕˋ").map { it.word }
        assertTrue("視/世 應排在 嗜 前面：${full.take(12)}", full.indexOf("視") < full.indexOf("嗜") && full.indexOf("世") < full.indexOf("嗜"))
    }

    @Test
    fun repeatedPickOnFullKeyboardWithToneRaisesRankQuickly() {
        // 全鍵盤打聲調時候選權重含 2000 萬的聲調加成；學習必須用詞庫原始權重算差距，否則每次只加 +1、怎麼選都升不上去
        var rank = 0
        for (n in 1..4) {
            val c = e.searchFullZhuyin("ㄐㄧㄝˇ")
            rank = c.indexOfFirst { it.word == "姐" }
            if (rank == 0) break
            e.learnPick("姐", "ㄐㄧㄝˇ", c.take(rank), c[rank].weight)
        }
        val final = e.searchFullZhuyin("ㄐㄧㄝˇ").map { it.word }
        assertEquals("連選 4 次內 姐 應升到第 1：${final.take(5)}", 0, final.indexOf("姐"))
    }

    @Test
    fun nineKeyWithoutToneRepeatedPickRaisesRankQuickly() {
        // 使用者回報：九鍵打 ㄐㄧㄝ（不選聲調）要的「姐」排很後面、怎麼選都升不上去
        var first = -1
        for (n in 1..4) {
            e.clear()
            "ㄐㄧㄝ".forEach { e.pressKey(KeyMapping.getKeyId(it)!!) }
            val c = e.getCandidates()
            val r = c.indexOfFirst { it.word == "姐" }
            assertTrue("姐 要在候選裡", r >= 0)
            if (r == 0) { first = n; break }
            e.learnPick("姐", c[r].zhuyin, c.take(r), c[r].weight)
        }
        assertTrue("連選 3 次內 姐 應升到第 1（實際 $first）", first in 1..4)
    }

    @Test
    fun wordsSplitByTheCorpusTokenizerAreNotLeftNearZero() {
        // 語料斷詞器會把「臉書、美白」切成兩個詞條；這類詞改以詞條相連的網站數估計，不可再是 0/1
        val w = HashMap<String, Int>()
        java.io.File("src/main/assets/dict_tw.txt").forEachLine {
            val p = it.split('\t'); if (p.size >= 3) w[p[0]] = maxOf(w[p[0]] ?: 0, p[2].toIntOrNull() ?: 0)
        }
        for (word in listOf("臉書", "美白", "保濕", "瘦身", "運營", "頂級", "中國大陸"))
            assertTrue("$word 的權重不該還是接近 0：${w[word]}", (w[word] ?: 0) >= 1000)
    }
}
