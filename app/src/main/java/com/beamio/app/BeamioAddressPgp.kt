package com.beamio.app
import network.conet.chat.BeamioSiCipherPost
import network.conet.chat.BeamioSiEndpoint
import network.conet.chat.BeamioChatPgpStore

import android.os.SystemClock
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.nio.charset.StandardCharsets
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/** One RPC attempt's outcome: a JSON-RPC hex result, or anything else (HTTP error, 429, JSON-RPC error, bad body, timeout). */
internal sealed class RpcReply {
    class Result(val hex: String) : RpcReply()
    class Failed(val retryAfterMs: Long?) : RpcReply()
}

/**
 * Retry and fallback for one read-only eth_call, under one budget of [budgetMs]. The primary RPC gets its first try,
 * then retries at +1.2 s and +2.3 s from its first failure (covers a ~2 s DNS negative cache). Only then does the
 * secondary RPC get tries, with a valid Retry-After (capped at [RETRY_AFTER_CAP_MS]) or 1 s and 2 s backoff plus jitter.
 * Returns null when no RPC gave a hex result in time; a null is never a "no record" answer.
 */
internal class AddressPgpRpcPolicy(
    private val rpcs: List<String>,
    private val post: (rpc: String, body: String, connectMs: Int, readMs: Int) -> RpcReply,
    private val now: () -> Long,
    /** False when the wait was interrupted. */
    private val pause: (Long) -> Boolean,
    private val jitterMs: () -> Long,
    private val budgetMs: Long = BUDGET_MS,
) {
    companion object {
        const val BUDGET_MS = 12_000L
        val PRIMARY_RETRY_AT_MS = longArrayOf(1_200L, 2_300L)
        const val SECONDARY_TRIES = 3
        const val RETRY_AFTER_CAP_MS = 3_000L
        const val CONNECT_CAP_MS = 4_000
        const val READ_CAP_MS = 6_000
        const val MIN_ATTEMPT_MS = 500L
    }

    fun call(body: String): String? {
        val deadline = now() + budgetMs
        val primary = rpcs.firstOrNull() ?: return null
        var firstFailureAt = -1L
        for (attempt in 0..PRIMARY_RETRY_AT_MS.size) {
            if (attempt > 0) {
                val wait = firstFailureAt + PRIMARY_RETRY_AT_MS[attempt - 1] - now()
                if (now() + maxOf(wait, 0L) >= deadline - MIN_ATTEMPT_MS) break
                if (wait > 0L && !pause(wait)) return null
            }
            val left = deadline - now()
            if (left < MIN_ATTEMPT_MS) break
            when (val reply = post(primary, body, capMs(CONNECT_CAP_MS, left), capMs(READ_CAP_MS, left))) {
                is RpcReply.Result -> return reply.hex
                is RpcReply.Failed -> if (firstFailureAt < 0L) firstFailureAt = now()
            }
        }
        val secondary = rpcs.getOrNull(1) ?: return null
        var retryAfter: Long? = null
        for (attempt in 0 until SECONDARY_TRIES) {
            if (attempt > 0) {
                val wait = retryAfter?.coerceIn(0L, RETRY_AFTER_CAP_MS)
                    ?: (if (attempt == 1) 1_000L else 2_000L) + jitterMs()
                if (now() + wait >= deadline - MIN_ATTEMPT_MS) break
                if (wait > 0L && !pause(wait)) return null
            }
            val left = deadline - now()
            if (left < MIN_ATTEMPT_MS) break
            when (val reply = post(secondary, body, capMs(CONNECT_CAP_MS, left), capMs(READ_CAP_MS, left))) {
                is RpcReply.Result -> return reply.hex
                is RpcReply.Failed -> retryAfter = reply.retryAfterMs
            }
        }
        return null
    }

    private fun capMs(cap: Int, left: Long): Int = minOf(cap.toLong(), left).toInt()
}

/**
 * Read-only AddressPGP `searchKey(address)` over CoNET RPC.
 * Mirrors iOS `BeamioAddressPgp`.
 */
object BeamioAddressPgp {
    private const val TAG = "BeamioAddressPgp"
    private const val CONTRACT = "0x684b0ac760cEE9c9b85de36d69746420648Cf9e2"
    /** bytes4(keccak256("searchKey(address)")) */
    private const val SELECTOR = "052f2778"
    private val RPCS = listOf(
        "https://rpc1.conet.network",
        "https://publicrpc.conet.network",
    )

    data class Keys(
        val userPgpKeyID: String,
        val userPublicKeyArmored: String,
        val routePgpKeyID: String,
        val routePublicKeyArmored: String,
        val routeOnline: Boolean,
    )

    /** Retry and fallback policy of one lookup; the clock, pauses and jitter are injected so tests never really wait. */
    private val rpcPolicy = AddressPgpRpcPolicy(
        rpcs = RPCS,
        post = { rpc, body, connectMs, readMs -> postRpc(rpc, body, connectMs, readMs) },
        now = { SystemClock.elapsedRealtime() },
        pause = { ms ->
            try {
                Thread.sleep(ms)
                true
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
        },
        jitterMs = { Random.nextLong(0L, 250L) },
    )

    private val cache = AddressPgpCache<Keys>(
        load = { eoa -> lookup(eoa) },
        complete = { keys ->
            keys.userPublicKeyArmored.contains("BEGIN PGP PUBLIC KEY") &&
                keys.routePublicKeyArmored.contains("BEGIN PGP PUBLIC KEY") && keys.routePgpKeyID.isNotBlank()
        },
        clock = { SystemClock.elapsedRealtime() },
    )

    private val prefetcher by lazy {
        ThreadPoolExecutor(2, 2, 30L, TimeUnit.SECONDS, LinkedBlockingQueue<Runnable>(8)) { task ->
            Thread(task, "address-pgp-prefetch").apply { isDaemon = true }
        }.apply { allowCoreThreadTimeOut(true) }
    }

    /**
     * The published keys of [address], at most ten minutes old (see [AddressPgpCache]). Used to pick and exclude relays.
     * A failed lookup is null, never an older value. Blocking.
     */
    fun searchKey(address: String): Keys? = cache.get(address)

    /** The keys published now, for a message sealed to them or a comparison with them. Never served from memory. Blocking. */
    fun searchKeyLatest(address: String): Keys? = cache.latest(address)

    /** Looks [address] up in the background so that the next [searchKey] needs no network. Returns at once, never throws. */
    fun prefetch(address: String) = cache.prefetch(address) { prefetcher.execute(it) }

    private fun lookup(eoa: String): Keys? {
        val addrWord = eoa.removePrefix("0x")
        val data = "0x${SELECTOR}000000000000000000000000$addrWord"
        val hex = ethCall(data) ?: return null
        val bytes = hexToBytes(hex.removePrefix("0x")) ?: return null
        if (bytes.size < 32 * 5) return null
        val userId = readString(bytes, 0, 0) ?: return null
        val userPub = readString(bytes, 0, 1) ?: return null
        val routeId = readString(bytes, 0, 2) ?: return null
        val routePub = readString(bytes, 0, 3) ?: return null
        val online = (u256(bytes, 32 * 4) ?: 0) != 0
        val routeArmor = decodeMaybeBase64Armor(routePub)
        if (!routeArmor.contains("BEGIN PGP PUBLIC KEY")) return null
        return Keys(
            userPgpKeyID = userId,
            userPublicKeyArmored = decodeMaybeBase64Armor(userPub),
            routePgpKeyID = routeId.trim(),
            routePublicKeyArmored = routeArmor,
            routeOnline = online,
        )
    }

    fun mailboxIp(routePgpKeyID: String, nodes: List<BeamioChatPgpStore.SiNode>): String? {
        val want = routePgpKeyID.trim().lowercase()
        if (want.isEmpty()) return null
        for (node in nodes) {
            val domain = node.domain.trim().lowercase()
            if (domain.isNotEmpty() &&
                (domain == want || domain.startsWith(want) || want.startsWith(domain))
            ) {
                return BeamioSiCipherPost.normalizeIp(node.ip)
            }
        }
        return null
    }

    private fun ethCall(data: String): String? {
        val body = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 1)
            .put("method", "eth_call")
            .put(
                "params",
                JSONArray()
                    .put(JSONObject().put("to", CONTRACT).put("data", data))
                    .put("latest"),
            )
            .toString()
        return rpcPolicy.call(body)
    }

    private fun postRpc(rpc: String, body: String, connectMs: Int, readMs: Int): RpcReply {
        var conn: HttpURLConnection? = null
        return try {
            conn = (BeamioSiEndpoint.openRegistryRpc(rpc) ?: return RpcReply.Failed(null)).apply {
                requestMethod = "POST"
                connectTimeout = connectMs
                readTimeout = readMs
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            OutputStreamWriter(conn.outputStream, StandardCharsets.UTF_8).use { it.write(body) }
            if (conn.responseCode !in 200..299) return RpcReply.Failed(retryAfterMs(conn))
            val text = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
            val hex = JSONObject(text).optString("result", "")
            if (hex.startsWith("0x") && hex.length > 2) RpcReply.Result(hex) else RpcReply.Failed(null)
        } catch (e: Exception) {
            Log.w(TAG, "eth_call failed rpc=$rpc: ${e.message}")
            RpcReply.Failed(null)
        } finally {
            conn?.disconnect()
        }
    }

    /** A Retry-After in whole seconds, as milliseconds; null when absent or not a number. */
    private fun retryAfterMs(conn: HttpURLConnection): Long? =
        conn.getHeaderField("Retry-After")?.trim()?.toLongOrNull()?.takeIf { it >= 0L }?.let { it * 1_000L }

    private fun decodeMaybeBase64Armor(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.contains("BEGIN PGP PUBLIC KEY")) return trimmed
        val compact = trimmed.filter { !it.isWhitespace() }
        return try {
            val decoded = String(Base64.decode(compact, Base64.DEFAULT), Charsets.UTF_8)
            if (decoded.contains("BEGIN PGP PUBLIC KEY")) decoded else trimmed
        } catch (_: Exception) {
            trimmed
        }
    }

    private fun u256(bytes: ByteArray, off: Int): Int? {
        if (off < 0 || off + 32 > bytes.size) return null
        for (i in 0 until 24) if (bytes[off + i].toInt() != 0) return null
        var v = 0L
        for (i in 24 until 32) {
            v = (v shl 8) or (bytes[off + i].toInt() and 0xff).toLong()
        }
        if (v > Int.MAX_VALUE) return null
        return v.toInt()
    }

    private fun readString(bytes: ByteArray, tup: Int, word: Int): String? {
        val rel = u256(bytes, tup + 32 * word) ?: return null
        val abs = tup + rel
        val len = u256(bytes, abs) ?: return null
        if (len >= 200_000 || abs + 32 + len > bytes.size) return null
        return String(bytes, abs + 32, len, Charsets.UTF_8)
    }

    private fun hexToBytes(hex: String): ByteArray? {
        if (hex.length % 2 != 0) return null
        return try {
            ByteArray(hex.length / 2) { i ->
                hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        } catch (_: Exception) {
            null
        }
    }
}
