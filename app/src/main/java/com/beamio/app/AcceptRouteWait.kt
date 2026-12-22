package com.beamio.app

/**
 * Answer-path wait (RULING-H46-android-r3 §二, A3 shell). The route selection and the key verdict wait run side by side and
 * share one deadline of [BUDGET_MS] from the start. The verdict is "known" once any verdict is recorded (pass, deny or
 * unconfirmed) or the deadline passes. The route is never cut short: the accept goes on only when the route has its result,
 * so a slow first node cannot make the tap end early. A cancelled wait (hang-up, revoke, account switch) returns at once,
 * and a late route result is dropped. Pure apart from the injected clock, sleep and callbacks; no lock is held here.
 */
internal class AcceptRouteWait<R : Any>(
    private val now: () -> Long = System::currentTimeMillis,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    private val budgetMs: Long = BUDGET_MS,
    private val pollMs: Long = POLL_MS,
) {
    companion object {
        const val BUDGET_MS = 8_000L
        const val POLL_MS = 50L
    }

    /** [route] is the selection result (null when none); [verdict] the last verdict seen, or null; [cancelled] when the wait was stopped. */
    class Outcome<R>(val route: R?, val verdict: String?, val cancelled: Boolean)

    private class Box<T> {
        @Volatile var done = false
        @Volatile var value: T? = null
    }

    fun run(route: () -> R?, verdict: () -> String?, cancelled: () -> Boolean): Outcome<R> {
        val start = now()
        val box = Box<R>()
        Thread({
            box.value = runCatching { route() }.getOrNull()
            box.done = true
        }, "accept-route").apply { isDaemon = true; start() }
        var seen: String? = null
        while (true) {
            if (cancelled()) return Outcome(null, seen, true)
            if (seen == null) seen = verdict()
            val verdictKnown = seen != null || now() - start >= budgetMs
            if (box.done && verdictKnown) return Outcome(box.value, seen, false)
            try {
                sleep(pollMs)
            } catch (e: InterruptedException) {
                return Outcome(null, seen, true)
            }
        }
    }
}
