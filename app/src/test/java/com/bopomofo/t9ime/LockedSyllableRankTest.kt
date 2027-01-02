package com.bopomofo.t9ime

import com.bopomofo.t9ime.engine.KeyMapping
import com.bopomofo.t9ime.engine.UserDictionaryManager
import com.bopomofo.t9ime.engine.ZhuyinT9Engine
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** 點左側注音鎖定第一個音節後，詞庫真詞（還原、手機）不能被「單字」與「單字拼起來的組合」擠到後面。 */
class LockedSyllableRankTest {
    private lateinit var e: ZhuyinT9Engine

    @Before fun setUp() {
        UserDictionaryManager.getInstance(null).clearDictionary()
        e = ZhuyinT9Engine(null)
        e.loadDictionaryForTest()
    }

    private fun topAfterLock(zhuyin: String, syllable: String): String {
        e.clear()
        for (k in KeyMapping.getSequence(zhuyin, ignoreTones = true)) e.pressKey(k)
        return e.confirmStepSyllable(syllable).first().word
    }

    @Test fun realWordBeatsSingleCharsAfterLock() {
        assertEquals("還原", topAfterLock("ㄏㄨㄢㄩㄢ", "ㄏㄨㄢ"))
        assertEquals("奇怪", topAfterLock("ㄑㄧㄍㄨㄞ", "ㄑㄧ"))
        assertEquals("手機", topAfterLock("ㄕㄡㄐㄧ", "ㄕㄡ"))
        assertEquals("工作", topAfterLock("ㄍㄨㄥㄗㄨㄛ", "ㄍㄨㄥ"))
    }

    /** 鎖定的音節帶聲調鍵時，選單字只能吃掉那個字的按鍵，不可多吃下一個字的第一鍵 */
    @Test fun pickingSingleCharAfterTonedLockKeepsTheRest() {
        e.clear()
        for (k in KeyMapping.getSequence("ㄕㄡ", ignoreTones = true)) e.pressKey(k)
        e.setTone('ˇ')
        for (k in KeyMapping.getSequence("ㄐㄧ", ignoreTones = true)) e.pressKey(k)
        e.confirmStepSyllable("ㄕㄡ")
        val singles = e.getCandidates().filter { it.word.length == 1 && it.consumedKeys > 0 }
        assertEquals("每個單字候選都只涵蓋ㄕㄡ兩鍵", setOf(2), singles.map { it.consumedKeys }.toSet())
        val single = singles.first { it.word == "手" }
        e.consumePrefixKeys(single.consumedKeys)
        assertEquals(KeyMapping.getSequence("ㄐㄧ", ignoreTones = true), e.getCurrentKeys())
    }
}
