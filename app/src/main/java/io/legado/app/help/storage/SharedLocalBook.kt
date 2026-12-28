package io.legado.app.help.storage

import androidx.annotation.Keep
import android.net.Uri
import io.legado.app.constant.BookType
import io.legado.app.data.entities.Book
import io.legado.app.help.book.isLocal
import io.legado.app.model.localBook.LocalBook
import splitties.init.appCtx
import java.io.File
import java.security.MessageDigest

@Keep internal data class SharedLocalBook(val sha256: String, val extensionName: String, val size: Long, val book: Book) {
    val filename get() = "$sha256.$extensionName.lgblob"
    fun validate() {
        check(sha256.matches(Regex("[0-9a-f]{64}")) && extensionName in setOf("txt", "epub") &&
            size in 1L..512L * 1024 * 1024 && book.bookUrl == "shared-local:$sha256" &&
            book.origin == "local" && book.name.isNotEmpty())
    }
    fun verify(file: File) { check(file.isFile && file.length() == size && digest(file) == sha256) }
    companion object {
        fun key(book: Book) = "local:${book.name}\u0000${book.author}"
        private fun digest(file: File): String {
            val sha = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input -> val buffer = ByteArray(65536); while (true) {
                val n = input.read(buffer); if (n < 0) break; sha.update(buffer, 0, n)
            } }
            return sha.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }
        fun collect(books: List<Book>, temporary: File): Map<String, Pair<SharedLocalBook, File>> = buildMap {
            books.filter { it.isLocal && it.originName.substringAfterLast('.').lowercase() in setOf("txt", "epub") }.forEach { original ->
                val ext = original.originName.substringAfterLast('.').lowercase()
                val staging = File.createTempFile("local-", ".$ext", temporary)
                LocalBook.getBookInputStream(original).use { input -> staging.outputStream().use { output ->
                    val buffer = ByteArray(65536); var size = 0L
                    while (true) { val n = input.read(buffer); if (n < 0) break; size += n
                        check(size <= 512L * 1024 * 1024); output.write(buffer, 0, n) }
                } }
                val sha = digest(staging)
                val book = original.copy(bookUrl = "shared-local:$sha", origin = "local", type = 0,
                    tocUrl = "", readConfig = null, customCoverUrl = null, remark = null,
                    lastCheckTime = 0, lastCheckCount = 0, syncTime = 0)
                if (book.coverUrl?.startsWith("file:") == true || book.coverUrl?.startsWith("content:") == true) book.coverUrl = null
                val value = SharedLocalBook(sha, ext, staging.length(), book)
                value.validate(); check(put(key(book), value to staging) == null)
            }
        }
    }
    fun install(file: File): Book {
        validate(); verify(file)
        val root = File(appCtx.filesDir, "shared-local-books")
        check(root.isDirectory || root.mkdirs())
        val target = root.resolve("$sha256.$extensionName")
        if (!target.exists()) file.copyTo(target)
        verify(target)
        return book.copy(bookUrl = Uri.fromFile(target).toString(), origin = BookType.localTag,
            originName = book.originName.ifBlank { target.name }, type = BookType.local or BookType.text, tocUrl = "", charset = null,
            totalChapterNum = 0, readConfig = null, latestChapterTime = target.lastModified())
    }
}
