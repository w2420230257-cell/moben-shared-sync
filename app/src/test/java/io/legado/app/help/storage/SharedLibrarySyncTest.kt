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
}
