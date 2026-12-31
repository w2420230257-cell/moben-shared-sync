package io.legado.app.help.storage

import android.util.AtomicFile
import com.google.gson.JsonParser
import io.legado.app.constant.AppLog
import io.legado.app.constant.BookType
import io.legado.app.data.appDb
import io.legado.app.data.entities.*
import androidx.room.withTransaction
import io.legado.app.domain.gateway.BackupSettingsGateway
import io.legado.app.domain.model.TextProcessAnchor
import io.legado.app.domain.model.TextProcessStyle
import io.legado.app.domain.model.BookContentProcessEngine
import io.legado.app.utils.MD5Utils
import org.koin.core.context.GlobalContext
import io.legado.app.lib.webdav.Authorization
import io.legado.app.lib.webdav.WebDav
import io.legado.app.utils.GSON
import io.legado.app.constant.PreferKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import splitties.init.appCtx
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/** Initial metadata adapter; original WebDAV progress and backups stay independent. */
internal object SharedLibraryWebDav {
    const val enabledKey = PreferKey.sharedLibrarySync
    private const val maxBytes = 64 * 1024 * 1024
    private const val folder = "LegadoSharedSyncV1/"
    private val mutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var lastAttempt = 0L
    private var cachedAccount: String? = null
    private var manifestCache = emptyMap<String, SharedLibraryCacheEntry>()

    fun schedule(force: Boolean = false) {
        if (!GlobalContext.get().get<BackupSettingsGateway>().currentSettings.sharedLibrarySync) return
        if (!force && System.currentTimeMillis() - lastAttempt < 60_000) return
        lastAttempt = System.currentTimeMillis()
        scope.launch {
            try { synchronize() }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { AppLog.put("Shared library sync failed: ${e.javaClass.simpleName}") }
        }
    }

    private fun shelf() = appDb.bookDao.all.filter { it.type and BookType.notShelf == 0 }
    private fun key(book: Book) = "book:${book.name}\u0000${book.author}"
    private fun memoKey(book: Book) = "memo:${book.name}\u0000${book.author}"
    private fun online(book: Book) = book.origin != "local" && book.origin != BookType.localTag &&
        book.type and BookType.local == 0 && !book.bookUrl.startsWith("file:") && !book.bookUrl.startsWith("content:")
    private fun wireType(type: Int) = when {
        type and BookType.video != 0 -> 4
        type and BookType.webFile != 0 -> 3
        type and BookType.image != 0 -> 2
        type and BookType.audio != 0 -> 1
        else -> 0
    }
    private fun androidType(type: Int) = when (type) {
        0 -> BookType.text; 1 -> BookType.audio; 2 -> BookType.image
        3 -> BookType.webFile; 4 -> BookType.video
        else -> error("invalid portable book type")
    }

    private fun snapshot(localFiles: Map<String, Pair<SharedLocalBook, File>>, legacyDeviceId: String): Map<String, String> = buildMap {
        fun add(key: String, item: Any) { check(put(key, GSON.toJson(item)) == null) }
        shelf().filter(::online).forEach { book ->
            add(key(book), book.copy(type = wireType(book.type), readConfig = null, remark = null,
                lastCheckTime = 0, lastCheckCount = 0, syncTime = 0))
        }
        appDb.bookSourceDao.all.forEach { add("source:${it.bookSourceUrl}", it.copy(respondTime = 180_000)) }
        appDb.bookGroupDao.all.filter { it.groupId > 0 }.forEach { add("group:${it.groupId}", it) }
        appDb.bookmarkDao.all.forEach { add("bookmark:${it.time}", it) }
        appDb.bookMarkingDao.all.forEach { mark ->
            val anchor = GSON.fromJson(mark.anchorJson, TextProcessAnchor::class.java)
            add("bookmark:${mark.createdAt}", mapOf("time" to mark.createdAt, "bookName" to mark.bookName,
                "bookAuthor" to mark.bookAuthor, "chapterIndex" to anchor.chapterIndex,
                "chapterPos" to (anchor.chapterPosition ?: 0), "chapterName" to mark.chapterName,
                "bookText" to anchor.selectedText, "content" to mark.note,
                "highlightColor" to "amber", "selectionLength" to anchor.selectedText.length.coerceAtLeast(1)))
        }
        appDb.replaceRuleDao.all.forEach { add("replace:${it.id}", it) }
        appDb.rssSourceDao.all.forEach { add("rss:${it.sourceUrl}", it) }
        appDb.rssStarDao.all.forEach { add("star:${it.origin}\u0000${it.link}", it) }
        appDb.ruleSubDao.all.forEach { add("subscription:${it.id}", it) }
        appDb.readRecordDao.all.forEach { SharedReadingRecord.from(it, appDb.readRecordDao.allDetail, legacyDeviceId).let { record -> add(record.key, record) } }
        localFiles.forEach { (key, entry) -> add(key, entry.first) }
        shelf().filter { online(it) || SharedLocalBook.key(it) in localFiles }.forEach { book ->
            book.remark?.takeIf { it.isNotEmpty() }?.let { add(memoKey(book), mapOf("content" to it)) }
        }
    }

    private inline fun <reified T : Any> applyItems(
        incoming: Map<String, SharedLibraryRecord>, category: String, items: List<T>,
        key: (T) -> String, delete: (T) -> Unit, put: (T) -> Unit
    ) {
        val existing = items.associateBy(key)
        incoming.filterKeys { it.startsWith("$category:") }.forEach { (identity, change) ->
            if (change.deleted) existing[identity]?.let(delete)
            else {
                val item = GSON.fromJson(change.value, T::class.java)
                check(key(item) == identity) { "shared sync identity mismatch" }
                put(item)
            }
        }
    }

    private suspend fun applyIncoming(incoming: Map<String, SharedLibraryRecord>, legacyDeviceId: String) {
        incoming.filterKeys { it.startsWith("book:") }.forEach { (identity, change) ->
            val existing = shelf().firstOrNull { key(it) == identity }
            check(existing == null || online(existing)) { "local/online book identity conflict" }
            if (change.deleted) existing?.let { appDb.bookDao.delete(it) }
            else {
                val book = GSON.fromJson(change.value, Book::class.java)
                check(key(book) == identity && online(book) && book.name.isNotBlank() && book.bookUrl.isNotBlank())
                book.type = androidType(book.type)
                if (existing != null) {
                    book.readConfig = existing.readConfig
                    book.remark = existing.remark
                    if (book.bookUrl == existing.bookUrl && book.origin == existing.origin && book.tocUrl == existing.tocUrl) {
                        book.lastCheckTime = existing.lastCheckTime; book.lastCheckCount = existing.lastCheckCount
                        book.syncTime = existing.syncTime
                        if (existing.durChapterTime > book.durChapterTime) {
                            book.durChapterTime = existing.durChapterTime; book.durChapterIndex = existing.durChapterIndex
                            book.durChapterPos = existing.durChapterPos; book.durChapterTitle = existing.durChapterTitle
                        }
                        appDb.bookDao.update(book)
                    } else if (book.bookUrl == existing.bookUrl) {
                        // The URL alone is not a sufficient edition identity.
                        appDb.bookChapterDao.delByBook(existing.bookUrl)
                        appDb.bookDao.update(book)
                    } else appDb.bookDao.replace(existing, book)
                } else appDb.bookDao.insert(book)
            }
        }
        applyItems(incoming, "source", appDb.bookSourceDao.all, { "source:${it.bookSourceUrl}" },
            { appDb.bookSourceDao.delete(it) }, { appDb.bookSourceDao.insert(it) })
        applyItems(incoming, "group", appDb.bookGroupDao.all.filter { it.groupId > 0 }, { "group:${it.groupId}" },
            { appDb.bookGroupDao.delete(it) }, { check(it.groupId > 0 && java.lang.Long.bitCount(it.groupId) == 1); appDb.bookGroupDao.insert(it) })
        // Bookmarks and highlights use one portable annotation identity. Both
        // are installed after the corresponding local book's path is resolved.
        incoming.filterKeys { it.startsWith("replace:") }.forEach { (identity, change) ->
            val old = appDb.replaceRuleDao.all.firstOrNull { "replace:${it.id}" == identity }
            if (change.deleted) old?.let { appDb.replaceRuleDao.delete(it) }
            else {
                val json = JsonParser.parseString(change.value).asJsonObject
                if (!json.has("order") && json.has("sortOrder")) json.add("order", json.get("sortOrder"))
                val rule = GSON.fromJson(json, ReplaceRule::class.java)
                check("replace:${rule.id}" == identity)
                appDb.replaceRuleDao.insert(rule)
            }
        }
        applyItems(incoming, "rss", appDb.rssSourceDao.all, { "rss:${it.sourceUrl}" },
            { appDb.rssSourceDao.delete(it) }, { appDb.rssSourceDao.insert(it) })
        applyItems(incoming, "star", appDb.rssStarDao.all, { "star:${it.origin}\u0000${it.link}" },
            { appDb.rssStarDao.delete(it.origin, it.link) }, { appDb.rssStarDao.insert(it) })
        applyItems(incoming, "subscription", appDb.ruleSubDao.all, { "subscription:${it.id}" },
            { appDb.ruleSubDao.delete(it) }, { appDb.ruleSubDao.insert(it) })
        incoming.filterKeys { it.startsWith("record:") }.forEach { (key, change) ->
            val old = appDb.readRecordDao.all.firstOrNull { SharedReadingRecord.from(it, emptyList(), legacyDeviceId).key == key }
            if (change.deleted) old?.let {
                appDb.readRecordDao.delete(it)
                appDb.readRecordDao.deleteSharedDetails(it.deviceId, it.bookName, it.bookAuthor)
            }
            else {
                val value = GSON.fromJson(change.value, SharedReadingRecord::class.java)
                check(value.key == key)
                val native = value.native(legacyDeviceId)
                appDb.readRecordDao.insert(native)
                value.dailyReadTimes?.forEach { (date, duration) ->
                    check(date.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")) && duration >= 0)
                    val prior = appDb.readRecordDao.getDetail(native.deviceId, native.bookName, native.bookAuthor, date)
                    appDb.readRecordDao.insertDetail(prior?.copy(readTime = duration) ?: io.legado.app.data.entities.readRecord.ReadRecordDetail(
                        native.deviceId, native.bookName, native.bookAuthor, date, readTime = duration))
                }
            }
        }
    }

    private suspend fun applyAnnotations(incoming: Map<String, SharedLibraryRecord>) {
        incoming.filterKeys { it.startsWith("bookmark:") }.forEach { (identity, change) ->
            val old = appDb.bookmarkDao.all.firstOrNull { "bookmark:${it.time}" == identity }
            val oldMark = appDb.bookMarkingDao.all.firstOrNull { "bookmark:${it.createdAt}" == identity }
            if (change.deleted) {
                old?.let { appDb.bookmarkDao.delete(it) }
                oldMark?.let { appDb.bookMarkingDao.delete(it.id) }
            } else {
                val json = JsonParser.parseString(change.value).asJsonObject
                if (!json.has("chapterPos") && json.has("chapterPosition")) json.add("chapterPos", json.get("chapterPosition"))
                val bookmark = GSON.fromJson(json, Bookmark::class.java)
                check("bookmark:${bookmark.time}" == identity)
                val length = json.get("selectionLength")?.takeUnless { it.isJsonNull }?.asInt ?: 0
                val color = json.get("highlightColor")?.takeUnless { it.isJsonNull }?.asString
                val owner = appDb.bookDao.getBook(bookmark.bookName, bookmark.bookAuthor)
                val selected = BookContentProcessEngine.normalizeProcessText(bookmark.bookText)
                if (length in 1..100_000 && color != null && owner != null && selected.isNotBlank()) {
                    old?.let { appDb.bookmarkDao.delete(it) }
                    val fill = when (color) {
                        "mint" -> 0x6685D7A6; "sky" -> 0x668AC9F5; "rose" -> 0x66F5A3B5; "lavender" -> 0x66C6AFF5
                        else -> 0x66F5D76E
                    }
                    val anchor = TextProcessAnchor(bookmark.chapterIndex, bookmark.chapterPos, selected,
                        normalizedTextHash = MD5Utils.md5Encode(selected))
                    appDb.bookMarkingDao.upsert(BookMarking(id = oldMark?.id ?: "shared:${bookmark.time}",
                        bookUrl = owner.bookUrl, bookName = bookmark.bookName, bookAuthor = bookmark.bookAuthor,
                        chapterIndex = bookmark.chapterIndex, anchorJson = GSON.toJson(anchor),
                        styleJson = oldMark?.styleJson ?: GSON.toJson(TextProcessStyle(bgColor = fill)),
                        note = bookmark.content, chapterName = bookmark.chapterName, createdAt = bookmark.time))
                } else {
                    oldMark?.let { appDb.bookMarkingDao.delete(it.id) }
                    appDb.bookmarkDao.insert(bookmark.copy(bookUrl = owner?.bookUrl.orEmpty()))
                }
            }
        }
        incoming.filterKeys { it.startsWith("memo:") }.forEach { (id, change) ->
            val book = shelf().firstOrNull { memoKey(it) == id } ?: return@forEach
            book.remark = if (change.deleted) null else JsonParser.parseString(change.value).asJsonObject.get("content").asString
            appDb.bookDao.update(book)
        }
    }

    private fun applyLocalBooks(incoming: Map<String, SharedLibraryRecord>, current: Map<String, Pair<SharedLocalBook, File>>,
                                downloads: Map<String, File>) {
        incoming.filterKeys { it.startsWith("local:") }.forEach { (identity, change) ->
            val existing = shelf().firstOrNull { SharedLocalBook.key(it) == identity }
            check(existing == null || !online(existing)) { "local/online book identity conflict" }
            if (change.deleted) {
                // Remove the shelf row, not the original book file.
                existing?.let { appDb.bookDao.delete(it) }
            } else {
                val value = GSON.fromJson(change.value, SharedLocalBook::class.java)
                value.validate(); check(SharedLocalBook.key(value.book) == identity)
                if (existing == null) {
                    val file = checkNotNull(downloads[identity])
                    appDb.bookDao.insert(value.install(file))
                } else {
                    val attachment = checkNotNull(current[identity])
                    check(attachment.first.sha256 == value.sha256) { "same title, different local file" }
                    val book = value.book.copy(bookUrl = existing.bookUrl, origin = existing.origin,
                        originName = existing.originName, type = existing.type, tocUrl = existing.tocUrl,
                        charset = existing.charset, readConfig = existing.readConfig, remark = existing.remark,
                        coverUrl = existing.coverUrl,
                        customCoverUrl = existing.customCoverUrl, totalChapterNum = existing.totalChapterNum,
                        latestChapterTime = existing.latestChapterTime)
                    if (existing.durChapterTime > book.durChapterTime) {
                        book.durChapterTime = existing.durChapterTime; book.durChapterTitle = existing.durChapterTitle
                        book.durChapterIndex = existing.durChapterIndex; book.durChapterPos = existing.durChapterPos
                    }
                    appDb.bookDao.update(book)
                }
            }
        }
    }

    private class LocalChangedDuringSync : IllegalStateException()

    suspend fun synchronize(): Int = mutex.withLock {
        for (attempt in 0..1) {
            try { return@withLock synchronizeAttempt() }
            catch (_: LocalChangedDuringSync) { delay(350L * (attempt + 1)) }
        }
        synchronizeAttempt()
    }

    private suspend fun synchronizeAttempt(): Int = withContext(Dispatchers.IO) {
        // Fixed stage names only; never log URLs, accounts, credentials or book data.
        var stage = "settings"
        try {
            val settings = GlobalContext.get().get<BackupSettingsGateway>().currentSettings
            if (!settings.sharedLibrarySync) return@withContext 0
            val server = settings.webDavUrl.trim().ifEmpty { "https://dav.jianguoyun.com/dav/" }
            val username = settings.webDavAccount
            val password = settings.webDavPassword
            // The partner has no private-library lock; do not publish private data silently.
            check(shelf().none { it.isPrivate } && appDb.bookGroupDao.all.none { it.isPrivate }) { "Private library requires separate migration" }
            check(username.isNotBlank() && password.isNotEmpty()) { "WebDAV is not configured" }
            val authorization = Authorization(username, password)
            val directory = server.trimEnd('/') + "/" + folder
            stage = "cloud-directory"
            check(WebDav(directory, authorization).makeAsDir()) { "cannot create sync directory" }
            val fingerprint = MessageDigest.getInstance("SHA-256").digest((server + "\u0000" + username).toByteArray())
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            val cacheFile = AtomicFile(File(appCtx.noBackupFilesDir, "shared-sync-cache-$fingerprint.json"))
            if (cachedAccount != fingerprint) {
                manifestCache = runCatching {
                    GSON.fromJson(cacheFile.readFully().decodeToString(), SharedLibraryCache::class.java).entries
                }.getOrDefault(emptyMap())
                cachedAccount = fingerprint
            }
            val stateFile = AtomicFile(File(appCtx.noBackupFilesDir, "shared-sync-$fingerprint.json"))
            stage = "read-local-state"
            val state = if (stateFile.baseFile.exists()) GSON.fromJson(stateFile.readFully().decodeToString(), SharedLibraryState::class.java)
                else SharedLibraryState()
            // Moben's legacy local reading records may use an empty device ID.
            // The iOS portable format requires a nonempty ID; keep it stable per actor.
            val legacyDeviceId = "legacy-local:${state.manifest.actor}"
            stage = "read-cloud-manifests"
            val files = WebDav(directory, authorization).listFiles().filter { !it.isDir && (it.displayName.endsWith(".lgsync") || it.displayName.endsWith(".lgsync2")) }
            check(files.size <= 4096)
            val nextCache = mutableMapOf<String, SharedLibraryCacheEntry>()
            val remote = files.associate { file ->
                val actor = UUID.fromString(file.displayName.take(36)).toString()
                check(file.displayName.startsWith(actor) && file.displayName.matches(Regex("[a-z0-9-]+\\.lgsync2?")) && file.size <= maxBytes)
                val strong = file.etag?.takeIf { it.isNotBlank() && !it.startsWith("W/") }
                val now = System.currentTimeMillis()
                val etag = strong?.let { "etag:$it:${file.size}:${file.lastModify}" }
                    ?: if (file.displayName.endsWith(".lgsync") && file.lastModify > 0 && file.size > 0)
                        "legacy:${file.lastModify}:${file.size}" else null
                val cached = manifestCache[file.displayName]
                if (etag != null && cached != null && cached.etag == etag && (strong != null || now - cached.verifiedAt in 0L..86_400_000L) && runCatching { SharedLibrarySync.validateFile(file.displayName, cached.manifest) }.isSuccess) {
                    nextCache[file.displayName] = cached
                    return@associate file.displayName to cached.manifest
                }
                val bytes = WebDav(directory + file.displayName, authorization).downloadInputStream().use { stream ->
                    val output = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (true) {
                        val read = stream.read(buffer)
                        if (read < 0) break
                        check(output.size() + read <= maxBytes)
                        output.write(buffer, 0, read)
                    }
                    output.toByteArray()
                }
                val manifest = GSON.fromJson(bytes.decodeToString(), SharedLibraryManifest::class.java)
                SharedLibrarySync.validateFile(file.displayName, manifest); check(manifest.actor == actor)
                if (etag != null) nextCache[file.displayName] = SharedLibraryCacheEntry(etag, manifest, now)
                file.displayName to manifest
            }
            check(remote.values.map { it.actor }.toSet().size <= 30)
            if (nextCache != manifestCache) {
                val output = cacheFile.startWrite()
                try { output.write(GSON.toJson(SharedLibraryCache(nextCache)).toByteArray()); cacheFile.finishWrite(output) }
                catch (e: Throwable) { cacheFile.failWrite(output); throw e }
            }
            manifestCache = nextCache
            val temporary = java.nio.file.Files.createTempDirectory(appCtx.cacheDir.toPath(), "shared-library-").toFile()
            try {
            stage = "snapshot"
            val localFiles = SharedLocalBook.collect(shelf(), temporary)
            val current = snapshot(localFiles, legacyDeviceId)
            stage = "merge-plan"
            var plan = SharedLibrarySync.plan(current, state, remote.values.toList())
            val downloads = mutableMapOf<String, File>()
            stage = "download-attachments"
            for ((key, change) in plan.incoming) {
                if (!key.startsWith("local:") || change.deleted || key in localFiles) continue
                val value = GSON.fromJson(change.value, SharedLocalBook::class.java)
                value.validate(); check(SharedLocalBook.key(value.book) == key)
                val path = temporary.resolve(value.filename)
                if (!path.exists()) {
                    WebDav(directory + value.filename, authorization).downloadInputStream().use { input ->
                        path.outputStream().use { output ->
                            val buffer = ByteArray(64 * 1024); var size = 0L
                            while (true) {
                                val read = input.read(buffer); if (read < 0) break
                                size += read; check(size <= value.size); output.write(buffer, 0, read)
                            }
                        }
                    }
                }
                value.verify(path); downloads[key] = path
            }
            lateinit var targetFiles: Map<String, Pair<SharedLocalBook, File>>
            stage = "verify-local-snapshot"
            appDb.withTransaction {
                val fresh = SharedLocalBook.collect(shelf(), temporary)
                if (snapshot(fresh, legacyDeviceId) != current) throw LocalChangedDuringSync()
                if (!state.initialized) appDb.bookGroupDao.all.filter { it.groupId > 0 }.forEach { group ->
                    plan.incoming["group:${group.groupId}"]?.value?.let { payload ->
                        check(GSON.fromJson(payload, BookGroup::class.java).groupName == group.groupName) {
                            "Group ID conflict; resolve duplicate groups before first sync"
                        }
                    }
                }
                stage = "apply-library"
                applyIncoming(plan.incoming, legacyDeviceId)
                stage = "apply-local-files"
                applyLocalBooks(plan.incoming, fresh, downloads)
                stage = "apply-annotations"
                applyAnnotations(plan.incoming)
                stage = "save-baseline"
                targetFiles = SharedLocalBook.collect(shelf(), temporary)
                plan = plan.copy(state = plan.state.copy(baseline = snapshot(targetFiles, legacyDeviceId)))
            }
            stage = "persist-state"
            val output = stateFile.startWrite()
            try { output.write(GSON.toJson(plan.state).toByteArray()); stateFile.finishWrite(output) }
            catch (e: Throwable) { stateFile.failWrite(output); throw e }
            val manifest = plan.state.manifest
            stage = "publish-manifest"
            val pending = SharedLibrarySync.pendingShards(manifest, remote)
            if (pending.isNotEmpty()) {
                for ((key, change) in pending.values.flatMap { it.records.entries }) {
                    if (!key.startsWith("local:") || change.deleted) continue
                    val value = GSON.fromJson(change.value, SharedLocalBook::class.java)
                    value.validate()
                    val blob = WebDav(directory + value.filename, authorization)
                    if (blob.exists()) continue
                    val file = checkNotNull(targetFiles[key]?.second ?: localFiles[key]?.second)
                    val stage = temporary.resolve("upload-${value.filename}")
                    if (!stage.exists()) file.copyTo(stage)
                    value.verify(stage)
                    blob.upload(stage)
                }
                for ((name, shard) in pending) {
                    SharedLibrarySync.validateFile(name, shard)
                    val bytes = GSON.toJson(shard).toByteArray()
                    check(bytes.size <= maxBytes)
                    WebDav(directory + name, authorization).upload(bytes, "application/json")
                }
            }
            plan.incoming.size
            } finally { temporary.deleteRecursively() }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) {
            AppLog.put("Shared library sync stage $stage: ${e.javaClass.simpleName}")
            throw e
        }
    }
}
