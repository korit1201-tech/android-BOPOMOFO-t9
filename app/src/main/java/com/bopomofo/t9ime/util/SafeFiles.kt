package com.bopomofo.t9ime.util

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.zip.CRC32

/** 使用者資料檔（個人詞庫、詞對）的安全讀寫輔助。 */
internal object SafeFiles {

    /** 先寫暫存檔並落盤，再改名取代：寫到一半被中斷時，原檔保持完整。失敗會丟例外，原檔不動。 */
    fun writeAtomic(file: File, text: String) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        try {
            FileOutputStream(tmp).use {
                it.write(text.toByteArray(Charsets.UTF_8))
                it.flush()
                try { it.fd.sync() } catch (_: IOException) {}
            }
            if (!tmp.renameTo(file)) throw IOException("無法以暫存檔取代 ${file.name}")
        } finally {
            tmp.delete()
        }
    }

    /**
     * 檔案讀不懂時，先把原檔原封不動另存一份（`原檔名.corrupt-內容雜湊`，同樣內容只存一份）。
     * @return 備份已存在或成功建立；false 代表還沒有備份，呼叫端不可覆寫原檔。
     */
    fun backupDamaged(file: File): Boolean = try {
        val bytes = file.readBytes()
        val crc = CRC32().apply { update(bytes) }.value
        val backup = File(file.parentFile, "${file.name}.corrupt-%08x".format(crc))
        if (!backup.exists() || backup.length() != bytes.size.toLong()) {
            val tmp = File(file.parentFile, backup.name + ".tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(backup)) { tmp.delete(); throw IOException("無法建立備份") }
        }
        true
    } catch (_: Exception) {
        false
    }
}
