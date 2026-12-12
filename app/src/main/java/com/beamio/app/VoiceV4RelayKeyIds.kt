package com.beamio.app

/**
 * Host-side armor → keyID resolution. The SDK's [network.conet.chat.BeamioGuardianNodeWatch.keyIdOfArmor]
 * is internal; the shell looks up the same keyID from the verified infrastructure node table
 * (domain == encryption-subkey keyID) or from an optional test override.
 */
internal object VoiceV4RelayKeyIds {
    @Volatile
    var override: ((String) -> String?)? = null

    fun of(armor: String): String? {
        override?.invoke(armor)?.let { return it }
        val want = norm(armor)
        if (want.isEmpty()) return null
        return BeamioVoiceV3.RelayNodes.all().firstOrNull { norm(it.armor) == want }?.domain
    }

    fun armorOf(keyId: String): String? {
        val want = keyId.trim().uppercase()
        if (want.isEmpty()) return null
        return BeamioVoiceV3.RelayNodes.all().firstOrNull { it.domain.equals(want, ignoreCase = true) }?.armor
            ?: overrideArmorByKeyId?.invoke(want)
    }

    @Volatile
    var overrideArmorByKeyId: ((String) -> String?)? = null

    fun clearOverrides() {
        override = null
        overrideArmorByKeyId = null
    }

    private fun norm(value: String) = value.replace("\r", "").trim()
}
