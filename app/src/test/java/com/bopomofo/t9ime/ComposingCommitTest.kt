package com.bopomofo.t9ime

import com.bopomofo.t9ime.engine.ComposingCommit
import com.bopomofo.t9ime.engine.DictEntry
import com.bopomofo.t9ime.engine.KeyMapping
import com.bopomofo.t9ime.engine.UserDictionaryManager
import com.bopomofo.t9ime.engine.ZhuyinT9Engine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 空白／Enter／標點要送出什麼，以及點候選算不算偏好。 */
class ComposingCommitTest {
    private lateinit var e: ZhuyinT9Engine
    private val um get() = UserDictionaryManager.getInstance(null)

    @Before fun setUp() {
        um.clearDictionary()
        e = ZhuyinT9Engine(null)
        e.loadDictionaryForTest()
    }

    private fun press(z: String) { for (k in KeyMapping.getSequence(z, ignoreTones = true)) e.pressKey(k) }

    /** 模擬輸入法服務：送出首選直到沒有組字，回傳上屏的文字與消耗的注音鍵數 */
    private fun flushT9(): Pair<String, Int> {
        val out = StringBuilder()
        var used = 0
        ComposingCommit.flush({ e.hasComposing() }, {
            val before = e.cleanKeyCount()
            val top = ComposingCommit.topForT9(e.getCandidates(), null, e.getKeyOnlyPreview(), before)
            out.append(top.word)
            if (top.partial != null) e.consumePrefixKeys(top.partial!!.consumedKeys) else e.clear()
            used += before - e.cleanKeyCount()
        })
        return out.toString() to used
    }

    @Test fun punctuationCommitsComposingFirst() {
        press("ㄐㄧㄣㄊㄧㄢ")
        assertEquals("今天", flushT9().first)
        assertFalse(e.hasComposing())
    }

    @Test fun spaceOnVeryLongInputKeepsEveryKey() {
        val z = "ㄨㄛㄐㄧㄣㄊㄧㄢㄨㄢㄕㄤㄧㄠㄑㄩㄔㄈㄢㄖㄢㄏㄡㄏㄨㄟㄐㄧㄚㄎㄢㄉㄧㄢㄕ"
        press(z)
        val n = e.cleanKeyCount()
        assertTrue(n > ZhuyinT9Engine.T9_MAX_DP_KEYS)
        val first = ComposingCommit.topForT9(e.getCandidates(), null, e.getKeyOnlyPreview(), n)
        assertTrue("超過上限時首選只涵蓋前幾鍵，其餘要留著", first.partial != null)
        val (text, used) = flushT9()
        assertEquals(n, used)
        assertTrue("不可只剩注音：$text", text.length >= 10 && text.none { it in 'ㄅ'..'ㄩ' })
    }

    @Test fun noCandidatesFallsBackToAllKeysNotJustFirstSyllable() {
        val top = ComposingCommit.topForT9(emptyList(), null, "ㄨㄛㄐㄧㄣ", 5)
        assertEquals("ㄨㄛㄐㄧㄣ", top.word)
        assertFalse(top.learn)
    }

    @Test fun replacedCharOnPartialTopKeepsRemainingKeys() {
        val top = ComposingCommit.topForT9(listOf(DictEntry("還", "ㄏㄨㄢˊ", 9, consumedKeys = 3)), "環", "", 6)
        assertEquals("環", top.partial!!.word)
        assertEquals(3, top.partial!!.consumedKeys)
    }

    // ── 全鍵盤：以畫面上的候選判斷 ──

    @Test fun fullKeyboardFirstCandidateIsAcceptNotPick() {
        val shown = e.searchFullZhuyin("ㄕㄡˇ")
        assertTrue("全鍵盤時引擎的九鍵候選本來就是空的", e.getCandidates().isEmpty())
        assertNull(ComposingCommit.skippedBefore(shown, shown[0], null, composing = true))
    }

    @Test fun fullKeyboardLaterCandidateLearnsAgainstSkippedOnes() {
        val shown = e.searchFullZhuyin("ㄕㄡˇ")
        val pick = shown[2]
        val skipped = ComposingCommit.skippedBefore(shown, pick, null, composing = true)!!
        assertEquals(shown.subList(0, 2).map { it.word }, skipped.map { it.word })
        e.markCommit(1)
        e.learnPick(pick.word, pick.zhuyin, skipped, pick.weight)
        assertTrue("被跳過的第一名要降權", um.boostNat(shown[0].word, shown[0].zhuyin) < 0.0)
        assertEquals(4, ComposingCommit.competitors(shown, shown[0].word).size)
    }

    @Test fun predictionsAndCustomWordsHaveNothingSkipped() {
        val shown = listOf(DictEntry("好", "", 5), DictEntry("們", "", 4))
        assertEquals(0, ComposingCommit.skippedBefore(shown, shown[1], null, composing = false)!!.size)
        assertEquals(0, ComposingCommit.skippedBefore(shown, DictEntry("自建", "ㄗˋ ㄐㄧㄢˋ", 1), null, composing = true)!!.size)
        // 逐字替換後插在最前面的預覽不是「預設第一名」
        assertEquals(0, ComposingCommit.skippedBefore(shown, shown[0], "好", composing = true)!!.size)
        assertNull(ComposingCommit.skippedBefore(shown, shown[1], "好", composing = true))
    }

    /** 顯示後才過期的上下文不可改變送出的字：送出時沿用最後一次按鍵時的上下文 */
    @Test fun fullKeyboardCommitMatchesDisplayedTopForSameContext() {
        e.loadBigramModelForTest(java.io.File("src/main/assets/bigram_core.bin"))
        for (ctx in listOf(null, "今天", "非常", "他")) for (z in listOf("ㄏㄣ", "ㄊㄧㄢㄑㄧ", "ㄕ", "ㄉㄜ")) {
            e.currentContextWord = ctx
            val shown = e.searchFullZhuyin(z).first()
            assertEquals(shown.word, ComposingCommit.topForFull(e.searchFullZhuyin(z).firstOrNull(), z).word)
        }
        // 已過期（null）的上下文與舊詞確實會得到不同排序，所以顯示與送出必須用同一個來源
        e.currentContextWord = null
        val differs = listOf("ㄏㄣ", "ㄏㄠ", "ㄕ", "ㄉㄜ", "ㄧㄠ", "ㄗㄞ").any { z ->
            listOf("非常", "今天", "我們", "不").any { e.searchFullZhuyin(z, it).first().word != e.searchFullZhuyin(z).first().word }
        }
        assertTrue(differs)
    }
}
