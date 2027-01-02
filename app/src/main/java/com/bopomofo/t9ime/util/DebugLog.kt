package com.bopomofo.t9ime.util

import com.bopomofo.t9ime.BuildConfig

/**
 * 會透露「使用者打了什麼」的除錯記錄（選字、注音、按鍵、語音辨識文字）一律走這裡：
 * 只有偵錯版會寫進 logcat；正式版連訊息字串都不會組出來。
 */
internal inline fun debugLog(tag: String, msg: () -> String) {
    if (BuildConfig.DEBUG) {
        try { android.util.Log.d(tag, msg()) } catch (_: Throwable) {}
    }
}
