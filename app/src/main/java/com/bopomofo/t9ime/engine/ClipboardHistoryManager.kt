package com.bopomofo.t9ime.engine

import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject

object ClipboardHistoryManager {
    private const val PREF_NAME = "ime_clipboard_prefs"
    private const val KEY_HISTORY = "clipboard_history"
    private const val KEY_TIMES = "clipboard_history_times"
    private const val MAX_ITEMS = 10

    /** 保留期限：複製超過這麼久的項目自動清除 */
    const val RETENTION_DAYS = 7
    private const val RETENTION_MS = RETENTION_DAYS * 86_400_000L

    /** 同 ClipDescription.EXTRA_IS_SENSITIVE；Android 13 以前的密碼管理器也會用這個鍵標記 */
    private const val EXTRA_SENSITIVE = "android.content.extra.IS_SENSITIVE"

    private val lock = Any()
    private val historyList = mutableListOf<String>()
    /** 各項目的複製時間；舊版沒有記錄的，從升級後第一次載入起算 */
    private val copiedAt = HashMap<String, Long>()

    /** 可注入的時鐘（單元測試用） */
    internal var clock: () -> Long = { System.currentTimeMillis() }
    private var isInitialized = false

    private val asyncExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "ime-clipboard-bg").apply { isDaemon = true }
    }

    fun init(context: Context) {
        synchronized(lock) {
            if (isInitialized) return
            val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            val jsonStr = prefs.getString(KEY_HISTORY, null)
            var needTrim = false
            if (!jsonStr.isNullOrEmpty()) {
                try {
                    val array = JSONArray(jsonStr)
                    for (i in 0 until array.length()) {
                        if (historyList.size < MAX_ITEMS) {
                            historyList.add(array.getString(i))
                        } else {
                            needTrim = true
                        }
                    }
                } catch (_: Exception) {}
            }
            val now = clock()
            val times = try { JSONObject(prefs.getString(KEY_TIMES, null) ?: "{}") } catch (_: Exception) { JSONObject() }
            for (text in historyList) {
                val t = times.optLong(text, 0L)
                if (t in 1..now) copiedAt[text] = t
                else { copiedAt[text] = now; needTrim = true }   // 沒有時間（剛從舊版升級）或時間在未來：從現在起算
            }
            if (dropExpiredLocked()) needTrim = true
            isInitialized = true
            if (needTrim) {
                save(context)
            }
        }
    }

    /** 移除超過保留期限的項目；回傳是否有移除 */
    private fun dropExpiredLocked(): Boolean {
        val now = clock()
        val removed = historyList.removeAll { now - (copiedAt[it] ?: now) > RETENTION_MS }
        if (removed) copiedAt.keys.retainAll(historyList.toSet())
        return removed
    }

    /** 清除過期項目並存檔 */
    fun purgeExpired(context: Context) {
        if (synchronized(lock) { dropExpiredLocked() }) save(context)
    }

    fun getHistory(): List<String> = synchronized(lock) {
        val now = clock()
        historyList.filter { now - (copiedAt[it] ?: now) <= RETENTION_MS }.take(MAX_ITEMS)
    }

    /** @param copiedTime 系統記錄的複製時間（0＝不明，當作現在）；已超過保留期限的不收，避免清掉後又從系統剪貼簿撿回來 */
    fun addClip(context: Context, text: String, copiedTime: Long = 0L) {
        if (text.isBlank() || text.length > 2000) return
        synchronized(lock) {
            val expired = dropExpiredLocked()
            val now = clock()
            val t = if (copiedTime in 1..now) copiedTime else now
            val known = copiedAt[text]
            if (known == null && now - t > RETENTION_MS) {
                if (!expired) return
            } else if (historyList.firstOrNull() == text && copiedTime <= (known ?: 0L)) {
                if (!expired) return   // 同一次複製，時間不重算
            } else {
                copiedAt[text] = maxOf(t, known ?: 0L)
                historyList.remove(text)
                historyList.add(0, text)
                while (historyList.size > MAX_ITEMS) {
                    copiedAt.remove(historyList.removeAt(historyList.lastIndex))
                }
            }
        }
        save(context)
    }

    /**
     * 從系統 ClipboardManager 主動同步最新內容
     * 專門解決 Android 10+ 背景輸入法無法收到 clipChanged 事件的問題
     * @return 成功取得並儲存的最新剪貼文字，若無或為密碼敏感內容則返回 null
     */
    fun syncFromSystem(context: Context, isPasswordInput: Boolean = false): String? {
        if (isPasswordInput) return null
        return try {
            val clipManager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
            if (!clipManager.hasPrimaryClip()) return null
            val clipData = clipManager.primaryClip ?: return null

            // 來源標記為敏感內容（如密碼管理器）的不存
            val description = clipData.description
            if (isSensitive(description)) return null

            if (clipData.itemCount > 0) {
                val item = clipData.getItemAt(0) ?: return null
                // 核心關鍵優化：優先直接取得記憶體中已存在的純文字，絕不盲目呼叫 coerceToText(context) 觸發 ContentResolver 跨應用 IPC 阻塞主執行緒
                val text = item.text?.toString() ?: try {
                    item.coerceToText(context)?.toString()
                } catch (_: Exception) {
                    null
                }
                if (!text.isNullOrBlank() && text.length <= 2000) {
                    val copied = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) description?.timestamp ?: 0L else 0L
                    addClip(context, text, copied)
                    text
                } else null
            } else null
        } catch (_: Exception) {
            null
        }
    }

    private fun isSensitive(description: ClipDescription?): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && description?.extras?.getBoolean(EXTRA_SENSITIVE, false) == true

    /**
     * 非同步同步剪貼簿內容（供 onStartInputView 呼叫，確保主執行緒 0ms 零阻塞）
     */
    fun syncFromSystemAsync(context: Context, isPasswordInput: Boolean = false) {
        if (isPasswordInput) return
        val appContext = context.applicationContext
        try {
            asyncExecutor.execute {
                try {
                    purgeExpired(appContext)
                    syncFromSystem(appContext, false)
                } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
    }

    fun removeClip(context: Context, text: String) {
        val removed = synchronized(lock) {
            copiedAt.remove(text)
            historyList.remove(text)
        }
        if (removed) {
            save(context)
        }
    }

    fun clearAll(context: Context) {
        val hadItems = synchronized(lock) {
            if (historyList.isNotEmpty()) {
                historyList.clear()
                copiedAt.clear()
                true
            } else {
                false
            }
        }
        if (hadItems) {
            save(context)
        }
    }

    private fun save(context: Context) {
        val times = JSONObject()
        val snapshot = synchronized(lock) {
            for (text in historyList) times.put(text, copiedAt[text] ?: clock())
            ArrayList(historyList)
        }
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val array = JSONArray()
        for (item in snapshot) {
            array.put(item)
        }
        prefs.edit().putString(KEY_HISTORY, array.toString()).putString(KEY_TIMES, times.toString()).apply()
    }
}
