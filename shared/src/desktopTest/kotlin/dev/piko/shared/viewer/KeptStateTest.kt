package dev.piko.shared.viewer

import dev.piko.shared.data.PikoCacheStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class KeptStateTest {
    private class Memory(var full: Boolean = false) : PikoCacheStore {
        val files = ConcurrentHashMap<String, String>()
        override suspend fun read(key: String): String? = files[key]
        override suspend fun write(key: String, value: String) {
            if (full) throw IllegalStateException("full")
            files[key] = value
        }
    }

    private fun state(store: PikoCacheStore) = KeptState(store, ListSerializer(Int.serializer()), emptyList(), "numbers") { list -> list.filter { it >= 0 } }

    @Test
    fun `changes from several places are not lost`() = runBlocking {
        val store = Memory()
        val kept = state(store)
        kept.open("me")
        (1..200).map { n -> async(Dispatchers.Default) { kept.change { it + n } } }.awaitAll()
        assertEquals((1..200).toSet(), kept.value.toSet())
        assertEquals(200, kept.value.size)
        val again = state(store)
        again.open("me")
        assertEquals(kept.value, again.value)
    }

    @Test
    fun `each account has its own and nothing is written before one is open`() = runBlocking {
        val store = Memory()
        val kept = state(store)
        kept.change { it + 1 }
        assertEquals(0, store.files.size)
        kept.open("me")
        assertEquals(emptyList(), kept.value)
        kept.change { it + 2 - 5 + -1 }
        assertEquals(listOf(2), kept.value)
        kept.open("you")
        assertEquals(emptyList(), kept.value)
        kept.open("me") { it + 9 }
        assertEquals(listOf(2, 9), kept.value)
        val again = state(store)
        again.open("me")
        assertEquals(listOf(2, 9), again.value)
    }

    @Test
    fun `what cannot be saved or read is not a failure`() = runBlocking {
        val store = Memory(full = true)
        val kept = state(store)
        kept.open("me")
        kept.change { it + 1 }
        assertEquals(listOf(1), kept.value)
        store.full = false
        kept.change { it + 2 }
        val key = store.files.keys.single()
        store.files[key] = "not json"
        kept.open("me")
        assertEquals(emptyList(), kept.value)
    }

    @Test
    fun `durable upload journal does not advance if saving fails or account changed`() = runBlocking {
        val store = Memory()
        val kept = state(store)
        kept.open("me")
        assertTrue(kept.changeForDurably("me") { it + 1 })
        store.full = true
        assertFailsWith<IllegalStateException> { kept.changeForDurably("me") { it + 2 } }
        assertEquals(listOf(1), kept.value)
        assertFalse(kept.changeForDurably("other") { it + 3 })
        store.full = false
        val again = state(store)
        again.open("me")
        assertEquals(listOf(1), again.value)
    }
}
