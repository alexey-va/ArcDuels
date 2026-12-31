package ru.ruscrafting.duels.domain

import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.CompletableFuture

const val MAX_DUEL_PRESETS: Int = 5

data class DuelPreset(
    val playerId: PlayerId,
    val slot: Int,
    val rules: DuelRules,
    val arenaSelection: ArenaSelection?,
    val updatedAt: Instant,
) {
    init {
        requirePresetSlot(slot)
    }
}

private fun requirePresetSlot(slot: Int) {
    require(slot in 1..MAX_DUEL_PRESETS) { "Preset slot must be between 1 and $MAX_DUEL_PRESETS" }
}

/** Both adapters compare and persist the full slot snapshot at MySQL DATETIME(3) precision. */
fun DuelPreset?.canonicalizedFor(playerId: PlayerId, slot: Int): DuelPreset? {
    requirePresetSlot(slot)
    if (this == null) return null
    require(this.playerId == playerId && this.slot == slot) { "Preset belongs to another player or slot" }
    return copy(updatedAt = updatedAt.truncatedTo(ChronoUnit.MILLIS))
}

interface DuelPresetRepository {
    fun presets(playerId: PlayerId): CompletableFuture<List<DuelPreset>>

    /**
     * Atomically replace the snapshot shown to the player. Null denotes an empty slot.
     * False means a conflicting value was left untouched. After an exceptional completion
     * reload the slot before attempting another change, as the commit may have succeeded.
     */
    fun compareAndSet(
        playerId: PlayerId,
        slot: Int,
        expected: DuelPreset?,
        replacement: DuelPreset?,
    ): CompletableFuture<Boolean>
}
