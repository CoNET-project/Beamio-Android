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
import java.util.concurrent.Callable
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.random.Random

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

    /**
     * Runs one request at a time per slot, at most [RPC_THREADS] in flight. A request stuck in DNS cannot be interrupted, so
     * when every slot is taken the next request fails at once instead of queueing.
     */
    private const val RPC_THREADS = 6
    private val rpcExecutor by lazy {
        ThreadPoolExecutor(RPC_THREADS, RPC_THREADS, 30L, TimeUnit.SECONDS, SynchronousQueue<Runnable>()) { task ->
            Thread(task, "address-pgp-rpc").apply { isDaemon = true }
        }
    }

    /** One attempt, with the wall-clock cap enforced here: the request is cancelled when [timeoutMs] passes. */
    private fun boundedPost(rpc: String, body: String, timeoutMs: Long): RpcReply {
        val timeout = timeoutMs.coerceAtLeast(1L)
        val future: Future<RpcReply> = try {
            rpcExecutor.submit(Callable { postRpc(rpc, body, timeout) })
        } catch (_: RejectedExecutionException) {
            return RpcReply.Failed(null)
        }
        return try {
            future.get(timeout, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
            RpcReply.Failed(null, timedOut = true)
        } catch (_: Exception) {
            future.cancel(true)
            RpcReply.Failed(null)
        }
    }

    /** Retry and fallback policy of one lookup; the clock, pauses and jitter are injected so tests never really wait. */
    private val rpcPolicy = AddressPgpRpcPolicy(
        rpcs = RPCS,
        post = { rpc, body, timeoutMs -> boundedPost(rpc, body, timeoutMs) },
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
        load = { eoa -> lookup(eoa, AddressPgpRpcPolicy.Kind.WAIT, rpcPolicy.deadline(AddressPgpRpcPolicy.Kind.WAIT)) },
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

    /** A new shared deadline for one operation of [kind] (accept, dial). Pass it to every lookup inside that operation. */
    internal fun newDeadline(kind: AddressPgpRpcPolicy.Kind): AddressPgpDeadline = rpcPolicy.deadline(kind)

    /**
     * The published keys of [address], at most ten minutes old (see [AddressPgpCache]), within the shared [deadline] of
     * [kind]: the lookup takes the remaining time, never a fresh budget. A failed lookup is null, never an older value.
     * Blocking; never call it on a hang-up, control or audio thread.
     */
    internal fun searchKeyWithin(address: String, kind: AddressPgpRpcPolicy.Kind, deadline: AddressPgpDeadline): Keys? =
        cache.get(address, source = { eoa -> lookup(eoa, kind, deadline) }, followerWaitMs = deadline.remaining())

    /** Inbound offers and the callee's own route: [searchKeyWithin] with a fresh wait budget. Blocking. */
    fun searchKey(address: String): Keys? =
        searchKeyWithin(address, AddressPgpRpcPolicy.Kind.WAIT, newDeadline(AddressPgpRpcPolicy.Kind.WAIT))

    /**
     * The fresh cached keys only, zero network: null when absent or stale. For hang-up, control and audio threads, which
     * must never wait on a lookup; a miss is followed by [prefetch] or a deferred full lookup on another thread.
     */
    fun peek(address: String): Keys? = cache.peek(address)

    /** The keys published now, for a message sealed to them or a comparison with them. Never served from memory. Blocking. */
    fun searchKeyLatest(address: String): Keys? = cache.latest(address)

    /** Looks [address] up in the background so that the next [peek] needs no network. Returns at once, never throws. */
    fun prefetch(address: String) = cache.prefetch(address) { prefetcher.execute(it) }

    private fun lookup(eoa: String, kind: AddressPgpRpcPolicy.Kind, deadline: AddressPgpDeadline): Keys? {
        val addrWord = eoa.removePrefix("0x")
        val data = "0x${SELECTOR}000000000000000000000000$addrWord"
        val hex = ethCall(data, kind, deadline) ?: return null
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

    private fun ethCall(data: String, kind: AddressPgpRpcPolicy.Kind, deadline: AddressPgpDeadline): String? {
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
        return rpcPolicy.call(body, kind, deadline)
    }

    /** One request, bounded by [timeoutMs] on both connect and read. The caller also cancels it on the wall clock. */
    private fun postRpc(rpc: String, body: String, timeoutMs: Long): RpcReply {
        var conn: HttpURLConnection? = null
        val timeout = timeoutMs.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
        return try {
            conn = (BeamioSiEndpoint.openRegistryRpc(rpc) ?: return RpcReply.Failed(null)).apply {
                requestMethod = "POST"
                connectTimeout = timeout
                readTimeout = timeout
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
