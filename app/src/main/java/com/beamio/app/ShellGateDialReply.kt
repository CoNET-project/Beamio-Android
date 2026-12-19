package com.beamio.app

/**
 * ACC-VC201-IMPL I2. When the shell gate refuses `prepareSystemCall` and the page sent a prepareId, the refused dial is
 * failed back to the page with `callDialerFailed` for that prepareId, as the old bridge did (`preparedDialRefused`).
 * Returns the prepareId to fail, or null when nothing is to be sent. No new event name or field.
 */
internal object ShellGateDialReply {
    fun prepareIdToFail(action: String, gateCode: String?, prepareId: String?): String? {
        if (gateCode == null || action != "prepareSystemCall") return null
        return prepareId?.trim()?.takeIf { it.isNotEmpty() }
    }
}
