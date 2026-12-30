package io.legado.app.help.storage

import androidx.annotation.Keep
import android.util.Base64
import io.legado.app.data.entities.readRecord.ReadRecord
import io.legado.app.data.entities.readRecord.ReadRecordDetail

@Keep internal data class SharedReadingRecord(
    val platform: String, val deviceId: String, val bookName: String, val author: String,
    val readTime: Long, val lastRead: Long, val dailyReadTimes: Map<String, Long>? = null
) {
    val key get() = "record:$platform\u0000$deviceId\u0000$bookName\u0000$author"
    fun native(legacyDeviceId: String? = null): ReadRecord {
        check(platform in setOf("ios", "android") && deviceId.isNotEmpty() && bookName.isNotEmpty() && readTime >= 0)
        check(platform != "ios" || author.isEmpty())
        val id = if (platform == "ios") prefix + Base64.encodeToString(deviceId.toByteArray(), Base64.NO_WRAP)
            else if (deviceId == legacyDeviceId) "" else deviceId
        return ReadRecord(id, bookName, author, readTime, lastRead)
    }
    companion object {
        private const val prefix = "shared-ios:"
        fun from(record: ReadRecord, details: List<ReadRecordDetail>, legacyDeviceId: String): SharedReadingRecord {
            val iosId = record.deviceId.takeIf { it.startsWith(prefix) }?.let {
                runCatching { Base64.decode(it.removePrefix(prefix), Base64.NO_WRAP).decodeToString() }.getOrNull()
            }
            val daily = details.filter { it.deviceId == record.deviceId && it.bookName == record.bookName && it.bookAuthor == record.bookAuthor }
                .associate { it.date to it.readTime }.takeIf { it.isNotEmpty() }
            return SharedReadingRecord(if (iosId == null) "android" else "ios", iosId ?: record.deviceId.ifBlank { legacyDeviceId },
                record.bookName, if (iosId == null) record.bookAuthor else "", record.readTime, record.lastRead, daily)
        }
    }
}
