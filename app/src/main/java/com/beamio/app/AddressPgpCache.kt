package com.beamio.app

import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException

/**
 * In-memory results of a public per-address lookup. A value is served for less than [ttlMs] after its lookup started,
 * on a monotonic clock. Only a value that passes [complete] is kept: a failed or partial lookup is never stored, is never
 * reported as a hit, and never brings an expired value back. Lookups of one address that overlap share a single [load];
 * when that one fails, its waiters get null and the next caller starts a new lookup. No lock is held during [load].
 */
internal class AddressPgpCache<V : Any>(
    private val load: (String) -> V?,
    private val complete: (V) -> Boolean,
    private val clock: () -> Long,
    private val ttlMs: Long = TTL_MS,
    private val maxEntries: Int = MAX_ENTRIES,
) {
    companion object {
        const val TTL_MS = 600_000L
        const val MAX_ENTRIES = 32
        private val ADDRESS = Regex("^0x[0-9a-f]{40}$")

        /** The one key form: trimmed lower case, or null when it is not an address. */
        fun keyOf(address: String): String? = address.trim().lowercase().takeIf { ADDRESS.matches(it) }
    }

    private class Entry<V>(val value: V, val at: Long)
    private class Flight<V> {
        val done = CountDownLatch(1)
        @Volatile var value: V? = null
    }

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry<V>>()
    private val flights = HashMap<String, Flight<V>>()
    private val queued = HashSet<String>()

    /** The fresh value, or the result of one lookup. Blocking; never call it on the main thread. */
    fun get(address: String): V? {
        val key = keyOf(address) ?: return null
        var owner = false
        val flight = synchronized(lock) {
            freshLocked(key)?.let { return it }
            flights[key] ?: Flight<V>().also { flights[key] = it; owner = true }
        }
        if (!owner) {
            return try {
                flight.done.await()
                flight.value
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                null
            }
        }
        try {
            flight.value = loadAndStore(key)
            return flight.value
        } finally {
            synchronized(lock) { flights.remove(key) }
            flight.done.countDown()
        }
    }

    /** Always asks the source. A complete result also refreshes the stored one. Blocking. */
    fun latest(address: String): V? = keyOf(address)?.let { loadAndStore(it) }

    /**
     * Fills the cache ahead of need through [execute]. It returns at once and never throws. Nothing is queued when a
     * fresh value exists or a lookup of the same address is queued or running.
     */
    fun prefetch(address: String, execute: (Runnable) -> Unit) {
        val key = keyOf(address) ?: return
        synchronized(lock) {
            if (freshLocked(key) != null || flights.containsKey(key) || !queued.add(key)) return
        }
        try {
            execute(Runnable {
                synchronized(lock) { queued.remove(key) }
                runCatching { get(key) }
            })
        } catch (_: RejectedExecutionException) {
            synchronized(lock) { queued.remove(key) }
        }
    }

    private fun freshLocked(key: String): V? {
        val entry = entries[key] ?: return null
        if (clock() - entry.at in 0L until ttlMs) return entry.value
        entries.remove(key)
        return null
    }

    private fun loadAndStore(key: String): V? {
        val startedAt = clock()
        val value = load(key) ?: return null
        if (complete(value)) synchronized(lock) {
            // A slow older lookup never replaces the result of a later one.
            val stored = entries[key]
            if (stored == null || stored.at <= startedAt) {
                entries.remove(key)
                entries[key] = Entry(value, startedAt)
                while (entries.size > maxEntries) entries.remove(entries.keys.first())
            }
        }
        return value
    }
}
