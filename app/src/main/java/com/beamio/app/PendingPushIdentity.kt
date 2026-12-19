package com.beamio.app

/**
 * The last bindPushIdentity payload the gate refused with not_ready (VC202 plan A replay). It is kept until a start succeeds
 * and the replay binds it; a replay that is still refused keeps it. Process-level only.
 */
internal object PendingPushIdentity {
    @Volatile
    private var payload: String? = null

    fun save(json: String) {
        payload = json
    }

    fun peek(): String? = payload

    fun clear() {
        payload = null
    }
}
