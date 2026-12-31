package io.legado.app.help.storage

import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

class SharedLibrarySyncTest {
    private val a = "11111111-1111-1111-1111-111111111111"
    private val b = "22222222-2222-2222-2222-222222222222"
    private fun state(actor: String) = SharedLibraryState(SharedLibraryManifest(actor = actor))

    @Test fun firstJoinAndDeletion() {
        val local = mapOf("source:a" to """{"enabled":true,"bookSourceUrl":"a"}""")
        val first = SharedLibrarySync.plan(local, state(a), emptyList()).state.copy(baseline = local)
        val second = SharedLibrarySync.plan(emptyMap(), state(b), listOf(first.manifest))
        assertEquals(local["source:a"], second.incoming["source:a"]?.value)
        assertTrue(second.state.manifest.records.isEmpty())
        val deleted = SharedLibrarySync.plan(emptyMap(), second.state.copy(baseline = local), listOf(first.manifest))
        assertTrue(deleted.state.manifest.records["source:a"]!!.deleted)
        val returned = SharedLibrarySync.plan(local, first, listOf(deleted.state.manifest))
        assertTrue(returned.incoming["source:a"]!!.deleted)
    }

    @Test fun preserveForeignFieldsWhenEditing() {
        val key = "source:test"
        val original = mapOf(key to """{"enabled":true,"foreign":"keep"}""")
        val remote = SharedLibrarySync.plan(original, state(a), emptyList()).state
        val joined = SharedLibrarySync.plan(emptyMap(), state(b), listOf(remote.manifest)).state
            .copy(baseline = mapOf(key to """{"enabled":true}"""))
        val edit = SharedLibrarySync.plan(mapOf(key to """{"enabled":false}"""), joined, listOf(remote.manifest))
        val json = JsonParser.parseString(edit.state.manifest.records[key]!!.value).asJsonObject
        assertFalse(json.get("enabled").asBoolean)
        assertEquals("keep", json.get("foreign").asString)
    }

    @Test fun emptyNewDeviceDoesNotResurrectTombstones() {
        val key = "source:deleted"
        val data = mapOf(key to """{"enabled":true}""")
        val first = SharedLibrarySync.plan(data, state(a), emptyList()).state.copy(baseline = data)
        val deleted = SharedLibrarySync.plan(emptyMap(), first, emptyList()).state
        val joined = SharedLibrarySync.plan(data, state(b), listOf(deleted.manifest))
        assertTrue(joined.incoming[key]!!.deleted)
        assertTrue(joined.state.manifest.records.isEmpty())
    }

    @Test fun concurrentEditsApplyMergedResultLocally() {
        val key = "book:test"
        val initial = mapOf(key to """{"group":4611686018427387904,"enabled":true,"position":10}""")
        val first = SharedLibrarySync.plan(initial, state(a), emptyList()).state.copy(baseline = initial)
        val joined = SharedLibrarySync.plan(emptyMap(), state(b), listOf(first.manifest)).state.copy(baseline = initial)
        val remoteChange = mapOf(key to """{"group":4611686018427387904,"enabled":false,"position":10}""")
        val remote = SharedLibrarySync.plan(remoteChange, first, emptyList()).state
        val localChange = mapOf(key to """{"group":4611686018427387904,"enabled":true,"position":20}""")
        val merged = SharedLibrarySync.plan(localChange, joined, listOf(remote.manifest))
        val result = JsonParser.parseString(merged.incoming[key]!!.value).asJsonObject
        assertFalse(result.get("enabled").asBoolean)
        assertEquals(20, result.get("position").asInt)
        assertEquals(4611686018427387904L, result.get("group").asLong)
    }

    @Test fun staleProgressCannotOverwriteChangedSource() {
        val key = "book:test"
        val initial = mapOf(key to """{"origin":"a","bookUrl":"a/book","tocUrl":"a/toc","durChapterIndex":10,"durChapterPos":5,"group":1}""")
        val first = SharedLibrarySync.plan(initial, state(a), emptyList()).state.copy(baseline = initial)
        val joined = SharedLibrarySync.plan(emptyMap(), state(b), listOf(first.manifest)).state.copy(baseline = initial)
        val switched = mapOf(key to """{"origin":"b","bookUrl":"b/book","tocUrl":"b/toc","durChapterIndex":4,"durChapterPos":8,"group":1}""")
        val remote = SharedLibrarySync.plan(switched, first, emptyList()).state
        val stale = mapOf(key to """{"origin":"a","bookUrl":"a/book","tocUrl":"a/toc","durChapterIndex":11,"durChapterPos":50,"group":2}""")
        val merged = SharedLibrarySync.plan(stale, joined, listOf(remote.manifest))
        val result = JsonParser.parseString(merged.incoming[key]!!.value).asJsonObject
        assertEquals("b", result["origin"].asString)
        assertEquals("b/book", result["bookUrl"].asString)
        assertEquals("b/toc", result["tocUrl"].asString)
        assertEquals(4, result["durChapterIndex"].asInt)
        assertEquals(8, result["durChapterPos"].asInt)
        assertEquals(2, result["group"].asInt)
    }

    @Test fun localSourceChangeMovesWholeSourceTuple() {
        val key = "book:test"
        val initial = mapOf(key to """{"origin":"a","bookUrl":"a/book","tocUrl":"a/toc","durChapterIndex":10,"durChapterPos":5}""")
        val first = SharedLibrarySync.plan(initial, state(a), emptyList()).state.copy(baseline = initial)
        val joined = SharedLibrarySync.plan(emptyMap(), state(b), listOf(first.manifest)).state.copy(baseline = initial)
        val remoteProgress = mapOf(key to """{"origin":"a","bookUrl":"a/book","tocUrl":"a/toc","durChapterIndex":15,"durChapterPos":90}""")
        val remote = SharedLibrarySync.plan(remoteProgress, first, emptyList()).state
        val switched = mapOf(key to """{"origin":"b","bookUrl":"b/book","tocUrl":"b/toc","durChapterIndex":10,"durChapterPos":5}""")
        val merged = SharedLibrarySync.plan(switched, joined, listOf(remote.manifest))
        val result = JsonParser.parseString(merged.state.manifest.records[key]!!.value).asJsonObject
        assertEquals("b", result["origin"].asString)
        assertEquals("b/book", result["bookUrl"].asString)
        assertEquals("b/toc", result["tocUrl"].asString)
        assertEquals(10, result["durChapterIndex"].asInt)
        assertEquals(5, result["durChapterPos"].asInt)
    }

    @Test fun trafficRegressionExistingLargeShelfOnlyUploadsProgressShard() {
        val key = "book:test"
        val initial = (0 until 1692).associate { "source:s$it" to """{"bookSourceUrl":"s$it","rule":"${"x".repeat(7200)}"}""" } +
            (key to """{"origin":"a","bookUrl":"a/book","tocUrl":"a/toc","durChapterIndex":10}""")
        val first = SharedLibrarySync.plan(initial, state(a), emptyList()).state.copy(baseline = initial)
        val legacy = mapOf("$a.lgsync" to first.manifest)
        assertTrue(SharedLibrarySync.pendingShards(first.manifest, legacy).isEmpty())
        val changed = initial + (key to """{"origin":"a","bookUrl":"a/book","tocUrl":"a/toc","durChapterIndex":11}""")
        val next = SharedLibrarySync.plan(changed, first, legacy.values.toList()).state
        val pending = SharedLibrarySync.pendingShards(next.manifest, legacy)
        assertEquals(1, pending.size)
        val shard = pending.values.single()
        assertEquals(setOf(key), shard.records.keys)
        assertTrue(com.google.gson.Gson().toJson(shard).toByteArray().size < 4096)
        SharedLibrarySync.validateFile(pending.keys.single(), shard)
        assertTrue(SharedLibrarySync.pendingShards(next.manifest, legacy + pending).isEmpty())
        val receiver = SharedLibrarySync.plan(emptyMap(), state(b), (legacy + pending).values.toList())
        assertEquals(11, JsonParser.parseString(receiver.incoming[key]!!.value).asJsonObject["durChapterIndex"].asInt)
        assertEquals(1693, receiver.incoming.size)
    }

    @Test fun shardDeletionSurvivesLegacyMigrationAndRetry() {
        val key = "source:gone"
        val data = mapOf(key to """{"bookSourceUrl":"gone"}""")
        val first = SharedLibrarySync.plan(data, state(a), emptyList()).state.copy(baseline = data)
        val legacy = mapOf("$a.lgsync" to first.manifest)
        val next = SharedLibrarySync.plan(emptyMap(), first, legacy.values.toList()).state
        val pending = SharedLibrarySync.pendingShards(next.manifest, legacy)
        assertTrue(pending.values.single().records[key]!!.deleted)
        assertTrue(SharedLibrarySync.pendingShards(next.manifest, legacy + pending).isEmpty())
        assertTrue(SharedLibrarySync.plan(data, state(b), (legacy + pending).values.toList()).incoming[key]!!.deleted)
        assertEquals("$a-source-1.lgsync2", SharedLibrarySync.shardName(a, "source:gone"))
    }
}
