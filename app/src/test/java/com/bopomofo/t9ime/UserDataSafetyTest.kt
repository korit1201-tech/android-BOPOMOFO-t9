package com.bopomofo.t9ime

import android.content.Context
import com.bopomofo.t9ime.engine.KeyMapping
import com.bopomofo.t9ime.engine.UserDictionaryManager
import com.bopomofo.t9ime.engine.ZhuyinT9Engine
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files

/** 個人詞庫與詞對檔：升級相容、讀壞了要留底、存檔不可寫壞原檔、刪詞要同步。 */
class UserDataSafetyTest {
    private lateinit var dir: File
    private val dict get() = File(dir, "bopomofo_user_dict.json")

    @Before fun setUp() {
        dir = Files.createTempDirectory("ime-userdata").toFile()
        UserDictionaryManager.getInstance(null).clearDictionary()
    }

    @After fun tearDown() {
        dir.deleteRecursively()
        UserDictionaryManager.getInstance(null).clearDictionary()
    }

    private fun context(): Context = object : android.content.ContextWrapper(null) {
        override fun getFilesDir(): File = dir
        override fun getApplicationContext(): Context = this
    }

    /** 每次都開一個新的管理器，等同 App 重新啟動 */
    private fun open(): UserDictionaryManager =
        UserDictionaryManager::class.java.getDeclaredConstructor(Context::class.java).apply { isAccessible = true }.newInstance(context())

    private fun save(m: UserDictionaryManager) =
        UserDictionaryManager::class.java.getDeclaredMethod("saveToFile").apply { isAccessible = true }.invoke(m)

    private fun schema3() = File(dir, "bopomofo_user_dict.schema3").writeText("3")

    private fun record(w: String, z: String, extra: String) =
        """{"word":"$w","zhuyin":"$z","lastUsed":${System.currentTimeMillis()},"t0":${System.currentTimeMillis()},$extra}"""

    @Test fun picksSurviveRestart() {
        schema3()
        val a = open()
        a.recordUsage("姐", "ㄐㄧㄝˇ", 700.0)
        a.recordUsage("姐", "ㄐㄧㄝˇ", 700.0)
        save(a)
        assertEquals("存檔再載入後，選用次數要還是 2，不是以分數取整的 1400", 2, open().getUsageCount("姐"))
    }

    @Test fun fileFrom2162UpgradesWithoutLoss() {
        schema3()
        dict.writeText("[" + listOf(
            record("手機", "ㄕㄡˇㄐㄧ", "\"count\":120,\"v\":2,\"pos\":120.4,\"neg\":0.5,\"f\":0,\"picks\":5"),
            record("柯文哲", "ㄎㄜ ㄨㄣˊ ㄓㄜˊ", "\"count\":4,\"v\":2,\"pos\":4.0,\"neg\":0.0,\"f\":1,\"picks\":1"),
            record("舊檔", "ㄐㄧㄡˋㄉㄤˋ", "\"count\":3,\"v\":2,\"pos\":3.0,\"neg\":0.0,\"f\":0")   // 沒有 picks
        ).joinToString(",") + "]")
        val m = open()
        assertEquals(3, m.getAllEntries().size)
        assertEquals(5, m.getUsageCount("手機"))
        assertEquals(3, m.getUsageCount("舊檔"))
        val e = m.getAllEntries().associateBy { it.word }
        assertEquals(120.4, e["手機"]!!.pos, 0.1)
        assertEquals(0.5, e["手機"]!!.neg, 0.01)
        assertTrue(e["柯文哲"]!!.custom)
        save(m)
        assertEquals(3, open().getAllEntries().size)
    }

    @Test fun damagedFileIsKeptBeforeBeingOverwritten() {
        schema3()
        val damaged = "[" + record("柯文哲", "ㄎㄜ ㄨㄣˊ ㄓㄜˊ", "\"count\":4,\"v\":2,\"pos\":4.0,\"f\":1,\"picks\":1") + ",{\"word\":\"手"
        dict.writeText(damaged)
        val m = open()
        m.recordUsage("新", "ㄒㄧㄣ")
        save(m)
        val backups = dir.listFiles()!!.filter { it.name.startsWith("bopomofo_user_dict.json.corrupt-") }
        assertEquals(1, backups.size)
        assertArrayEquals(damaged.toByteArray(), backups[0].readBytes())
        assertEquals(1, open().getUsageCount("新"))   // 之後照常能用
    }

    @Test fun oneBadRecordDoesNotLoseTheOthers() {
        schema3()
        dict.writeText("[" + record("甲", "ㄐㄧㄚˇ", "\"count\":2,\"v\":2,\"pos\":2.0,\"picks\":2") + ",{\"zhuyin\":\"x\"}," +
            record("乙", "ㄧˇ", "\"count\":2,\"v\":2,\"pos\":2.0,\"picks\":2") + "]")
        assertEquals(setOf("甲", "乙"), open().getAllEntries().map { it.word }.toSet())
        assertEquals(1, dir.listFiles()!!.count { ".corrupt-" in it.name })
        open()
        assertEquals("同樣內容只留一份", 1, dir.listFiles()!!.count { ".corrupt-" in it.name })
    }

    /** 對舊檔建立硬連結：就地覆寫會改到連結的內容，先寫暫存檔再改名則不會 */
    @Test fun bigramFileIsReplacedAtomically() {
        File(dir, "learning_schema_2").writeText("2")
        val f = File(dir, "user_bigram.json")
        val old = "{\"幫我\":{\"查\":500}}"
        f.writeText(old)
        val link = File(dir, "link")
        Files.createLink(link.toPath(), f.toPath())
        val e = ZhuyinT9Engine(context())
        assertEquals(500, e.getBigramBoost("幫我", "查"))
        ZhuyinT9Engine::class.java.getDeclaredMethod("saveBigramToFile").apply { isAccessible = true }.invoke(e)
        assertTrue(f.readText().contains("查"))
        assertEquals("存檔不可就地覆寫原檔", old, link.readText())
        assertFalse(File(dir, "user_bigram.json.tmp").exists())
        e.close()
    }

    // ── 刪除自建詞要同步移出索引 ──

    private fun engine() = ZhuyinT9Engine(null).apply { loadDictionaryForTest() }

    private fun t9(e: ZhuyinT9Engine, z: String): List<String> {
        e.clear()
        for (k in KeyMapping.getSequence(z, ignoreTones = true)) e.pressKey(k)
        return e.getCandidates().map { it.word }
    }

    @Test fun deletedCustomWordLeavesEveryIndex() {
        val um = UserDictionaryManager.getInstance(null)
        val e = engine()
        val before = t9(e, "ㄌㄚㄈㄥㄇㄠ")
        val beforeInitials = e.searchFullZhuyin("ㄌㄈㄇ").map { it.word }
        e.learnCustomWord("拉風貓", "ㄌㄚ ㄈㄥ ㄇㄠ")
        assertEquals("拉風貓", t9(e, "ㄌㄚㄈㄥㄇㄠ").first())
        assertTrue("拉風貓" in e.searchFullZhuyin("ㄌㄚㄈㄥㄇㄠ").map { it.word })
        um.removeEntry("拉風貓")
        assertEquals(before, t9(e, "ㄌㄚㄈㄥㄇㄠ"))
        assertFalse("拉風貓" in e.searchFullZhuyin("ㄌㄚㄈㄥㄇㄠ").map { it.word })
        assertEquals(beforeInitials, e.searchFullZhuyin("ㄌㄈㄇ").map { it.word })
    }

    /** 詞庫重新載入時由個人詞庫補進去的詞，以及匯入的詞，刪除後也要移出；其他自建詞與詞庫原有的詞不受影響 */
    @Test fun deletingOneWordKeepsOthersAndDictionaryWords() {
        val um = UserDictionaryManager.getInstance(null)
        um.importFromStream(ByteArrayInputStream("拉風貓\tㄌㄚ ㄈㄥ ㄇㄠ\t4\t0\t1\n拉風狗\tㄌㄚ ㄈㄥ ㄍㄡˇ\t4\t0\t1\n".toByteArray()))
        val e = engine()
        e.learnWord("手機", "ㄕㄡˇㄐㄧ")
        val phoneBefore = e.searchFullZhuyin("ㄕㄡˇㄐㄧ").map { it.word }
        assertTrue("手機" in phoneBefore)
        um.removeEntry("拉風貓")
        um.removeEntry("手機")
        assertFalse("拉風貓" in t9(e, "ㄌㄚㄈㄥㄇㄠ"))
        assertEquals("拉風狗", t9(e, "ㄌㄚㄈㄥㄍㄡ").first())
        assertTrue("手機" in e.searchFullZhuyin("ㄕㄡˇㄐㄧ").map { it.word })
        assertNull(um.getAllEntries().firstOrNull { it.word == "手機" })
    }
}
