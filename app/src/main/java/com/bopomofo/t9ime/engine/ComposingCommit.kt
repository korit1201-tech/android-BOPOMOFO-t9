package com.bopomofo.t9ime.engine

/**
 * 「組字中的內容要送出什麼、算不算使用者的偏好」的判斷（純函式，供輸入法服務使用，方便單元測試）。
 */
object ComposingCommit {

    /**
     * 空白、Enter、標點要送出的首選。
     * @property partial 不是 null 時，首選只涵蓋前幾個按鍵：要走部分上屏，其餘按鍵留著繼續組字。
     */
    class Top(val word: String, val zhuyin: String, val learn: Boolean, val partial: DictEntry? = null)

    fun isPartial(entry: DictEntry, cleanKeyCount: Int): Boolean = entry.consumedKeys in 1 until cleanKeyCount

    /** 全鍵盤：第一名候選；沒有候選就送出注音原文（不學習）。 */
    fun topForFull(top: DictEntry?, buffer: String): Top = Top(top?.word ?: buffer, top?.zhuyin ?: "", learn = top != null)

    /**
     * 九鍵：第一名候選（或使用者逐字替換過的 [customWord]）。
     * 完全沒有候選時送出 [keyPreview]（全部按鍵的注音），不可只送第一個音節而丟掉其餘按鍵。
     */
    fun topForT9(candidates: List<DictEntry>, customWord: String?, keyPreview: String, cleanKeyCount: Int): Top {
        val top = candidates.firstOrNull()
        if (top != null && isPartial(top, cleanKeyCount)) {
            val entry = if (customWord == null) top else top.copy(word = customWord, zhuyin = "")
            return Top(entry.word, entry.zhuyin, learn = true, partial = entry)
        }
        if (customWord != null) return Top(customWord, "", learn = true)
        if (top == null) return Top(keyPreview, "", learn = false)
        return Top(top.word, top.zhuyin, learn = true)
    }

    /**
     * 以「畫面上實際顯示的候選」判斷這次點選：
     * 第一名＝接受預設，回傳 null；其他＝偏離預設的明確選擇，回傳被跳過的前面幾名（供負向學習）。
     * 沒在組字（點的是聯想詞）、或不在候選列裡（自建詞、逐字替換過的詞）：明確選擇，但沒有被跳過的。
     */
    fun skippedBefore(displayed: List<DictEntry>, entry: DictEntry, customWord: String?, composing: Boolean): List<DictEntry>? {
        if (!composing) return emptyList()
        val c = if (customWord == null) displayed else displayed.filter { it.word != customWord }
        val i = c.indexOfFirst { it.word == entry.word }
        return when {
            i == 0 -> null
            i < 0 -> emptyList()
            else -> c.subList(0, i).toList()
        }
    }

    /** 接受預設時，排在後面的同長度候選（前 4 個），供引擎把它們累積的正向分數打折 */
    fun competitors(displayed: List<DictEntry>, word: String): List<DictEntry> =
        displayed.filter { it.word != word && it.word.length == word.length }.take(4)

    /**
     * 把組字中的內容全部送出：反覆送出首選，直到沒有組字。部分上屏一次只送一個詞，所以需要重複；
     * 每次至少消耗一個按鍵，[maxRounds] 只是避免意外的無窮迴圈。
     */
    inline fun flush(isComposing: () -> Boolean, commitTop: () -> Unit, maxRounds: Int = 128) {
        var n = 0
        while (isComposing() && n++ < maxRounds) commitTop()
    }
}
