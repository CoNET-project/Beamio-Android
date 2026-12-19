package com.beamio.app

import network.conet.chat.BeamioEntryPool
import network.conet.chat.BeamioSiEndpoint
import network.conet.chat.EntryPostTarget
import network.conet.chat.EntryTransport

/**
 * Test-only injection for [VoiceV4RelayHttp]: the JVM has no SDK roster, so addresses come from the same
 * validator the SDK uses (https only, [BeamioSiEndpoint.parsePostUrl]) and reports go nowhere.
 */
internal object RelayHttpTestSeams {
    /** The old https-only endpoint, as addresses. A name the validator refuses gives no address. */
    fun httpsOnly() {
        VoiceV4RelayHttp.targetsOf = { domain, _ ->
            BeamioSiEndpoint.postUrl(domain)?.let(BeamioSiEndpoint::parsePostUrl)
                ?.let { listOf(EntryPostTarget(it, EntryTransport.HTTPS_DOMAIN)) } ?: emptyList()
        }
        VoiceV4RelayHttp.outcomeSink = {}
    }

    /** Explicit plan: [targets] in order; a single-attempt caller gets only the first. */
    fun plan(vararg targets: EntryPostTarget) {
        VoiceV4RelayHttp.targetsOf = { _, singleAttempt -> if (singleAttempt) targets.take(1) else targets.toList() }
    }

    /** Back to the production seams (the SDK pool and its reporting). */
    fun reset() {
        VoiceV4RelayHttp.targetsOf = { domain, singleAttempt -> BeamioEntryPool.postTargets(domain, singleAttempt) }
        VoiceV4RelayHttp.outcomeSink = { BeamioEntryPool.reportOutcome(it) }
    }
}
