package com.beamio.app.nativekey

/**
 * Process-level shell signals that stand in for a key for the gate ([ShellNoKeyGate.answer]), VC202 plan A.
 * - [accepted]: the shell accepted an ok pwaWalletSync ack, so a qualified mnemonic reached this process.
 * - [storedEoaLegal]: the stored account, read at the cold start, is a legal address.
 * Both live only as long as the process.
 */
object NativeMnemonicAcceptance {
    @Volatile
    var accepted: Boolean = false

    @Volatile
    var storedEoaLegal: Boolean = false

    /** True when either shell signal says the device holds a key for this process. */
    fun hasKeySignal(): Boolean = accepted || storedEoaLegal
}
