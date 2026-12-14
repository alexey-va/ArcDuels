package ru.ruscrafting.duels.paper

import ru.ruscrafting.duels.domain.PlayerId

/** Stores objective progress once per side; contested zones pause capture. */
internal class MultiplayerHillCaptureTracker {
    private val progress = linkedMapOf<PlayerId, Long>()
    private val sideOwners = linkedMapOf<String, PlayerId>()

    @Synchronized
    fun tick(contenders: Set<PlayerId>, sideOf: (PlayerId) -> String, elapsedTicks: Long): Map<PlayerId, Long> {
        require(elapsedTicks > 0) { "Objective tick duration must be positive" }
        val players = contenders.iterator()
        if (!players.hasNext()) return progress.toMap()
        val side = sideOf(players.next())
        while (players.hasNext()) {
            if (sideOf(players.next()) != side) return progress.toMap()
        }
        val key = sideOwners.getOrPut(side) { contenders.minBy { it.value } }
        progress.merge(key, elapsedTicks, Long::plus)
        return progress.toMap()
    }

    @Synchronized
    fun reset() {
        progress.clear()
        sideOwners.clear()
    }
}
