package dev.piko.shared.viewer

import dev.piko.shared.data.PikoCacheStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlin.concurrent.Volatile

/**
 * 存在手机上的一份东西，按账号分开。几处同时改也不丢：改一次存一次，一个接一个来。
 *
 * 读随时可以。[tidy] 是存之前要去掉的。存不下只是下次打开会少这一点，不影响用。
 */
internal class KeptState<T>(
    private val store: PikoCacheStore,
    private val serializer: KSerializer<T>,
    private val empty: T,
    private val name: String,
    private val tidy: (T) -> T = { it },
) {
    private val turn = Mutex()
    private var account = ""

    @Volatile
    var value: T = empty
        private set

    /** 换账号。[upgrade] 把旧的一份改成现在的样子，变了就存。 */
    suspend fun open(account: String, upgrade: (T) -> T = { it }) = turn.withLock {
        val loaded = store.read(key(account))?.let { text -> runCatching { JSON.decodeFromString(serializer, text) }.getOrNull() }
        this.account = account
        value = loaded ?: empty
        if (loaded == null) return@withLock
        val now = upgrade(loaded)
        if (now != loaded) keep(now)
    }

    suspend fun change(block: (T) -> T) = turn.withLock { keep(block(value)) }

    /** 账号切换时，旧任务不得把处理结果写进新账号。 */
    suspend fun changeFor(owner: String, block: (T) -> T): Boolean = turn.withLock {
        if (account != owner || owner.isEmpty()) return@withLock false
        keep(block(value))
        true
    }

    /** For upload journals: never advance in memory if durable storage or read-back fails. */
    suspend fun changeForDurably(owner: String, block: (T) -> T): Boolean = turn.withLock {
        if (account != owner || owner.isEmpty()) return@withLock false
        val next = tidy(block(value))
        val encoded = JSON.encodeToString(serializer, next)
        store.write(key(account), encoded)
        check(store.read(key(account)) == encoded) { "Durable state verification failed" }
        value = next
        true
    }

    private suspend fun keep(next: T) {
        value = tidy(next)
        if (account.isEmpty()) return
        try {
            store.write(key(account), JSON.encodeToString(serializer, value))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // 下次改的时候再存
        }
    }

    private fun key(account: String) = "$name-${accountKey(account)}.json"

    private companion object {
        val JSON = Json { ignoreUnknownKeys = true }
    }
}
