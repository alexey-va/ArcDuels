package ru.ruscrafting.duels.redis

import ru.ruscrafting.duels.domain.DuelMode

internal fun requireKitCatalogFingerprint(value: String): String {
    require(value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }) {
        "Kit fingerprint must be lowercase SHA-256 hex"
    }
    return value
}

internal fun requireKitFingerprintForMode(
    mode: DuelMode,
    fingerprint: String?,
) {
    when (mode) {
        DuelMode.KIT -> requireKitCatalogFingerprint(requireNotNull(fingerprint) { "KIT mode requires a kit fingerprint" })
        DuelMode.OWN_INVENTORY -> require(fingerprint == null) { "OWN_INVENTORY mode forbids a kit fingerprint" }
    }
}
