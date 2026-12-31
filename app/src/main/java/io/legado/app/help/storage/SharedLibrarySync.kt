package io.legado.app.help.storage

import androidx.annotation.Keep
import com.google.gson.JsonParser
import java.util.UUID

/** Shared with the iOS client's SharedLibrarySync.swift. Each device owns one manifest. */
@Keep internal data class SharedLibraryRecord(
    val clock: Long, val actor: String, val deleted: Boolean, val value: String?
) {
    val stamp get() = "$clock:$actor"
    fun newer(other: SharedLibraryRecord): Boolean =
        clock > other.clock || clock == other.clock && actor > other.actor
}

@Keep internal data class SharedLibraryManifest(
    val schema: Int = 1,
    val actor: String,
    val records: MutableMap<String, SharedLibraryRecord> = linkedMapOf()
) {
    fun validate() {
        require(schema == 1 && UUID.fromString(actor).toString() == actor && records.size <= 100_000)
        records.forEach { (key, record) ->
            require(key.isNotEmpty() && key.toByteArray().size <= 16_384 && record.actor == actor)
            require(record.clock > 0 && record.clock < Long.MAX_VALUE - 100_000 && record.deleted == (record.value == null))
            require((record.value?.toByteArray()?.size ?: 0) <= 4 * 1024 * 1024)
        }
    }
}

@Keep internal data class SharedLibraryState(
    val manifest: SharedLibraryManifest = SharedLibraryManifest(actor = UUID.randomUUID().toString()),
    val initialized: Boolean = false,
    val baseline: Map<String, String> = emptyMap(),
    val seen: Map<String, String> = emptyMap()
)

@Keep internal data class SharedLibraryCacheEntry(val etag: String, val manifest: SharedLibraryManifest, val verifiedAt: Long = 0)
@Keep internal data class SharedLibraryCache(val entries: Map<String, SharedLibraryCacheEntry> = emptyMap())

internal data class SharedLibraryPlan(val state: SharedLibraryState, val incoming: Map<String, SharedLibraryRecord>)

internal object SharedLibrarySync {
    private val shardCategories = setOf("book", "source", "group", "bookmark", "replace", "rss", "star", "subscription", "record", "local", "memo")

    // The original .lgsync manifests remain readable and are never rewritten by
    // a V2 client. A small, deterministic bucket holds only post-V1 changes.
    fun shardName(actor: String, key: String): String {
        val category = key.substringBefore(':').takeIf { it in shardCategories } ?: "other"
        var hash = 0x811c9dc5u
        key.toByteArray(Charsets.UTF_8).forEach { hash = (hash xor it.toUByte().toUInt()) * 0x01000193u }
        return "$actor-$category-${(hash and 15u).toString(16)}.lgsync2"
    }

    fun validateFile(name: String, manifest: SharedLibraryManifest) {
        manifest.validate()
        if (name.endsWith(".lgsync")) check(name == "${manifest.actor}.lgsync")
        else check(manifest.records.isNotEmpty() && manifest.records.keys.all { shardName(manifest.actor, it) == name })
    }

    fun pendingShards(manifest: SharedLibraryManifest, remote: Map<String, SharedLibraryManifest>): Map<String, SharedLibraryManifest> {
        val published = mutableMapOf<String, SharedLibraryRecord>()
        remote.values.filter { it.actor == manifest.actor }.forEach { m ->
            m.records.forEach { (key, record) -> if (published[key]?.let { record.newer(it) } != false) published[key] = record }
        }
        val result = linkedMapOf<String, SharedLibraryManifest>()
        manifest.records.forEach { (key, record) ->
            val previous = published[key]
            if (previous != null && !record.newer(previous)) return@forEach
            val name = shardName(manifest.actor, key)
            val shard = result.getOrPut(name) { SharedLibraryManifest(actor = manifest.actor,
                records = remote[name]?.records?.toMutableMap() ?: linkedMapOf()) }
            shard.records[key] = record
        }
        return result
    }
    // These fields describe the selected edition, not independent metadata.
    // A position from one edition must never overwrite another edition's position.
    private val sourceIdentity = setOf("origin", "bookUrl", "tocUrl")
    private val sourceBound = sourceIdentity + setOf("originName", "type", "variable", "charset",
        "latestChapterTitle", "latestChapterTime", "totalChapterNum", "durChapterIndex",
        "durChapterPos", "durChapterTitle", "durChapterTime", "originOrder")

    private fun overlay(key: String, value: String, before: String?, remote: String?): String {
        if (before == null || remote == null) return value
        val old = JsonParser.parseString(before).asJsonObject
        val local = JsonParser.parseString(value).asJsonObject
        val result = JsonParser.parseString(remote).asJsonObject
        val isBook = key.startsWith("book:")
        val localChangedSource = isBook && sourceIdentity.any { old.get(it) != local.get(it) }
        val remoteChangedSource = isBook && sourceIdentity.any { old.get(it) != result.get(it) }
        (old.keySet() + local.keySet()).forEach { field ->
            if (isBook && field in sourceBound && (localChangedSource || remoteChangedSource)) {
                if (localChangedSource) {
                    if (local.has(field)) result.add(field, local.get(field)) else result.remove(field)
                }
                return@forEach
            }
            if (old.get(field) != local.get(field)) {
                if (local.has(field)) result.add(field, local.get(field)) else result.remove(field)
            }
        }
        return result.toString()
    }
    fun plan(local: Map<String, String>, state: SharedLibraryState,
             remote: List<SharedLibraryManifest>): SharedLibraryPlan {
        val own = state.manifest.copy(records = state.manifest.records.toMutableMap())
        val winners = linkedMapOf<String, SharedLibraryRecord>()
        var clock = 0L
        (remote + own).forEach { manifest ->
            manifest.validate()
            manifest.records.forEach { (key, record) ->
                clock = maxOf(clock, record.clock)
                if (manifest.actor == own.actor && own.records[key]?.let { record.newer(it) } != false) own.records[key] = record
                if (winners[key]?.let { record.newer(it) } != false) winners[key] = record
            }
        }
        val editedKeys = mutableSetOf<String>()
        (local.keys + state.baseline.keys).sorted().forEach { key ->
            val value = local[key]
            val edited = if (state.initialized) value != state.baseline[key] else value != null && key !in winners
            if (edited) {
                val payload = value?.let { overlay(key, it, state.baseline[key], winners[key]?.value) }
                val record = SharedLibraryRecord(++clock, own.actor, value == null, payload)
                own.records[key] = record
                winners[key] = record
                editedKeys.add(key)
            }
        }
        val seen = state.seen.toMutableMap()
        val incoming = linkedMapOf<String, SharedLibraryRecord>()
        winners.forEach { (key, record) ->
            if (seen[key] != record.stamp &&
                (if (key in editedKeys) record.value != local[key]
                 else record.actor != own.actor || state.manifest.records[key] != record)) incoming[key] = record
            seen[key] = record.stamp
        }
        own.validate()
        return SharedLibraryPlan(state.copy(manifest = own, initialized = true, seen = seen), incoming)
    }
}
