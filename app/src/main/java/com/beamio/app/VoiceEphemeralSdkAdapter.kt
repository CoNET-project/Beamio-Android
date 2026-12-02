package com.beamio.app

import network.conet.chat.BeamioConetChatModule
import org.json.JSONObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** Host adapter for the pinned SDK's four native calls; private keys stay inside the SDK. */
internal class VoiceEphemeralSdkAdapter(
    private val api: Api = SdkApi,
    private val timeoutMs: Long = 10_000L,
) {
    interface Api {
        fun prepare(role: String, sid: String, needPgp: Boolean): JSONObject
        fun forget(sid: String): JSONObject
        fun tempSig(sid: String, text: String): JSONObject
        fun decryptInner(sid: String, armor: String): JSONObject
    }

    private val worker = Executors.newCachedThreadPool { job -> Thread(job, "voice-v4-sdk").apply { isDaemon = true } }
    private val owned = ConcurrentHashMap.newKeySet<String>()
    private val preparing = ConcurrentHashMap.newKeySet<String>()
    private val cancelled = ConcurrentHashMap.newKeySet<String>()
    private val lock = Any()

    private fun fail(code: String) = JSONObject().put("ok", false).put("error", code)

    fun prepare(role: String, sid: String, needPgp: Boolean): JSONObject {
        if (role !in setOf("caller", "callee") || !VoiceV4Wire.id.matches(sid)) return fail("bad_request")
        synchronized(lock) {
            if (sid in owned || !preparing.add(sid)) return fail("bad_request")
            cancelled.remove(sid)
        }
        val expired = AtomicBoolean(false)
        val done = CompletableFuture<JSONObject>()
        worker.execute {
            val result = runCatching { api.prepare(role, sid, needPgp) }.getOrElse { fail("not_ready") }
            if (expired.get()) {
                // A timed-out prepare must never resurrect a call. SDK Forget is idempotent.
                runCatching { api.forget(sid) }
                preparing.remove(sid)
            } else {
                done.complete(result)
            }
        }
        return try {
            val result = done.get(timeoutMs, TimeUnit.MILLISECONDS)
            val c = result.optJSONObject("channel")
            if (c != null && !needPgp && !c.has("tempPgpFpr")) c.put("tempPgpFpr", "")
            val pgpOk = c != null && if (needPgp) {
                val armor = VoiceV4Wire.string(c, "tempPgpArmor")
                armor != null && VoicePgpArmorFingerprint.of(armor) == VoiceV4Wire.string(c, "tempPgpFpr")
            } else {
                VoiceV4Wire.string(c, "tempPgpFpr") == "" && !c.has("tempPgpArmor")
            }
            if (result.optBoolean("ok") && c != null && c.optString("sid") == sid && VoiceV4Wire.channel(
                    JSONObject(c.toString()).put("auth", JSONObject())) && pgpOk) {
                val live = synchronized(lock) { if (sid in cancelled) false else { owned.add(sid); true } }
                if (live) result else { runCatching { api.forget(sid) }; fail("not_ready") }
            } else {
                if (result.optBoolean("ok")) runCatching { api.forget(sid) }
                if (result.optBoolean("ok")) fail("keygen_failed") else result
            }
        } catch (_: TimeoutException) {
            expired.set(true)
            worker.execute {
                runCatching { api.forget(sid) }
                if (done.isDone) preparing.remove(sid)
            }
            fail("timeout")
        } catch (_: Exception) {
            expired.set(true)
            worker.execute {
                runCatching { api.forget(sid) }
                if (done.isDone) preparing.remove(sid)
            }
            fail("not_ready")
        } finally {
            if (!expired.get()) preparing.remove(sid)
        }
    }

    fun forget(sid: String): JSONObject {
        if (!VoiceV4Wire.id.matches(sid)) return fail("bad_request")
        val known = synchronized(lock) {
            val held = owned.remove(sid) || sid in preparing
            if (held) cancelled.add(sid)
            held
        }
        if (!known) return JSONObject().put("ok", true)
        val done = CompletableFuture<JSONObject>()
        worker.execute { done.complete(runCatching { api.forget(sid) }.getOrElse { fail("not_ready") }) }
        return try { done.get(timeoutMs, TimeUnit.MILLISECONDS) }
        catch (_: TimeoutException) { fail("timeout") }
        catch (_: Exception) { fail("not_ready") }
    }

    fun tempSig(sid: String, text: String): JSONObject = call(sid) { api.tempSig(sid, text) }
    fun decryptInner(sid: String, armor: String): JSONObject = call(sid) { api.decryptInner(sid, armor) }

    private fun call(sid: String, block: () -> JSONObject): JSONObject {
        if (!VoiceV4Wire.id.matches(sid)) return fail("bad_request")
        if (sid !in owned) return fail("unknown_sid")
        val done = CompletableFuture<JSONObject>()
        worker.execute { done.complete(runCatching(block).getOrElse { fail("not_ready") }) }
        return try { done.get(timeoutMs, TimeUnit.MILLISECONDS) }
        catch (_: TimeoutException) { fail("timeout") }
        catch (_: Exception) { fail("not_ready") }
    }

    private object SdkApi : Api {
        override fun prepare(role: String, sid: String, needPgp: Boolean) = BeamioConetChatModule.voiceEphemeralPrepare(role, sid, needPgp)
        override fun forget(sid: String) = BeamioConetChatModule.voiceEphemeralForget(sid)
        override fun tempSig(sid: String, text: String) = BeamioConetChatModule.voiceEphemeralTempSig(sid, text)
        override fun decryptInner(sid: String, armor: String) = BeamioConetChatModule.voiceEphemeralDecryptInner(sid, armor)
    }
}

internal object VoiceV4Keys { val shared = VoiceEphemeralSdkAdapter() }
