package com.beamio.app

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Keeps the process running while a chat send that the user started is still
 * on its way, and only that long.
 *
 * Leaving the app right after Send used to freeze the process (Samsung freezes
 * a background app within about a second) before the native module had signed,
 * encrypted and posted the message: the page then showed "Failed". Beamio does
 * not run in the background after the user leaves, so this hold only lets a
 * send already in progress finish: it ends at the module's answer for that send
 * or after [MAX_HOLD_MS], whichever comes first.
 *
 * The hold is an expedited job (allowed after the app left the screen, no
 * notification) plus a partial wake lock for the screen-off case.
 */
object BeamioChatSendHold {
    private const val TAG = "BeamioChatSend"
    private const val JOB_ID = 0x5E4D
    /** Upper bound for one send: the module tries up to 4 entries of 8 s each. */
    internal const val MAX_HOLD_MS = 45_000L
    private val SEND_COMMANDS = setOf("send", "sendGroup", "issueGroupRoster", "issueGroupTombstone")

    /** One entry per send instance. The SDK echoes [INST_FIELD] on the ack of the send that carried it. */
    private val book = SendHoldBook(MAX_HOLD_MS)
    private const val INST_FIELD = "shellInst"
    /** instance → its own timeout, so the answer of that instance can cancel it and nothing else's. */
    private val timers = ConcurrentHashMap<Long, Runnable>()
    private val main = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile
    internal var runningJob: BeamioChatSendHoldJob? = null

    /** A page command reached the native module. Send commands start the hold. */
    fun onCommand(context: Context, body: JSONObject) {
        // The mark is the shell's own. A page-supplied one is dropped before anything else, for every command, so only a mark put below reaches the SDK.
        body.remove(INST_FIELD)
        val type = body.optString("type", "")
        if (type !in SEND_COMMANDS) return
        val reqId = body.optInt("reqId", 0)
        if (reqId <= 0) return
        val app = context.applicationContext
        val inst = book.begin(reqId, SystemClock.elapsedRealtime())
        // The mark travels to the SDK with the command and comes back on its ack; the page never sees it (removed in onModuleEvent).
        runCatching { body.put(INST_FIELD, inst) }
        Log.i(TAG, "send hold begin type=$type reqId=$reqId inst=$inst inFlight=${book.size()}")
        main.post {
            acquireWakeLock(app)
            scheduleJob(app)
        }
        // Never longer than one send can take. This timer belongs to this instance only.
        val timer = Runnable { timers.remove(inst); if (book.timeout(inst)) afterEnd(inst, reqId, "timeout") }
        timers[inst] = timer
        main.postDelayed(timer, MAX_HOLD_MS)
    }

    /** Every module event on its way to the page: the ack for a held send ends its hold. */
    fun onModuleEvent(payload: JSONObject) {
        val event = payload.optJSONObject("event") ?: return
        // The mark is the shell's own: whatever the answer is, it does not reach the page.
        val inst = if (event.has(INST_FIELD)) (event.opt(INST_FIELD) as? Number)?.toLong() else null
        event.remove(INST_FIELD)
        if (book.isEmpty()) return
        if (event.optString("type") != "ack") return
        val reqId = event.optInt("reqId", 0)
        val ended = book.answer(reqId, inst) ?: return
        timers.remove(ended)?.let { main.removeCallbacks(it) }
        afterEnd(ended, reqId, if (event.optBoolean("ok", false)) "ack" else "ack_error")
    }

    fun hasInFlight(): Boolean {
        book.prune(SystemClock.elapsedRealtime())
        return !book.isEmpty()
    }

    private fun afterEnd(inst: Long, reqId: Int, reason: String) {
        Log.i(TAG, "send hold end reqId=$reqId inst=$inst reason=$reason inFlight=${book.size()}")
        main.post { releaseIfIdle() }
    }

    /** Main thread. */
    private fun releaseIfIdle() {
        if (hasInFlight()) return
        wakeLock?.let { lock -> runCatching { if (lock.isHeld) lock.release() } }
        wakeLock = null
        runningJob?.finishHold()
    }

    /** Main thread. */
    private fun acquireWakeLock(context: Context) {
        if (wakeLock?.isHeld == true) return
        val pm = context.getSystemService(PowerManager::class.java) ?: return
        wakeLock = runCatching {
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "beamio:chatSend").apply {
                setReferenceCounted(false)
                acquire(MAX_HOLD_MS)
            }
        }.getOrNull()
    }

    /** Main thread. */
    private fun scheduleJob(context: Context) {
        if (runningJob != null) return
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
        // Scheduling the same id again would stop a job that is already running.
        if (scheduler.getPendingJob(JOB_ID) != null) return
        val info = JobInfo.Builder(JOB_ID, ComponentName(context, BeamioChatSendHoldJob::class.java))
            .apply { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setExpedited(true) }
            .build()
        val result = runCatching { scheduler.schedule(info) }
        Log.i(
            TAG,
            "send hold job scheduled=${result.getOrNull() == JobScheduler.RESULT_SUCCESS} " +
                "err=${result.exceptionOrNull()?.message}",
        )
    }
}

/** Does no work itself: it only keeps the process unfrozen while [BeamioChatSendHold] has sends in flight. */
class BeamioChatSendHoldJob : JobService() {
    private var params: JobParameters? = null
    private val main = Handler(Looper.getMainLooper())

    override fun onStartJob(params: JobParameters): Boolean {
        if (!BeamioChatSendHold.hasInFlight()) return false
        this.params = params
        BeamioChatSendHold.runningJob = this
        Log.i("BeamioChatSend", "send hold job running")
        // Safety net: the job never outlives one send.
        main.postDelayed({ finishHold() }, BeamioChatSendHold.MAX_HOLD_MS)
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        clear()
        return false
    }

    /** Main thread. */
    fun finishHold() {
        val p = params ?: return
        clear()
        Log.i("BeamioChatSend", "send hold job finished")
        jobFinished(p, false)
    }

    private fun clear() {
        params = null
        main.removeCallbacksAndMessages(null)
        if (BeamioChatSendHold.runningJob === this) BeamioChatSendHold.runningJob = null
    }
}
