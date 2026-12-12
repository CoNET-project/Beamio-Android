package com.beamio.app

/**
 * Test-side wrapper over the shell's CVC2 encoder. It returns the encoded frame and fails the test when the encoder
 * refuses the input (the encoder's own `null` result). The product code has no test-only entry point.
 */
internal fun encodeCvc2OrFail(sid: String, key: String, wk: String, kind: Int, role: Int, seq: Long,
                              captureMs: Long, frameId: Long, payload: ByteArray, nonce: ByteArray): ByteArray =
    requireNotNull(VoiceV4Cvc2Sender.tryEncode(sid, key, wk, kind, role, seq, captureMs, frameId, payload, nonce))
