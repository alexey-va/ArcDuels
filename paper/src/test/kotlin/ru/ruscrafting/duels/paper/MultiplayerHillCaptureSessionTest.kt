package ru.ruscrafting.duels.paper

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.entity.Player
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.testing.PaperAudienceEffectObservation
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation
import ru.ruscrafting.duels.domain.DuelObjectiveType
import ru.ruscrafting.duels.domain.MatchEndReason
import ru.ruscrafting.duels.domain.MultiplayerRoster
import ru.ruscrafting.duels.domain.PlayerId

class MultiplayerHillCaptureSessionTest : StringSpec({
    "both teammates see the first holder's capture time when the lower UUID takes over" {
        withHillMatch(::teamRoster) { paper, harness ->
            val (lower, higher) = listOf(harness.players[0], harness.players[2]).sortedBy { it.uniqueId }
            val team = setOf(lower.uniqueId, higher.uniqueId)
            val center = Location(lower.world, 0.5, 80.0, 0.5)
            val away = Location(lower.world, 10.5, 80.0, 0.5)
            harness.players.forEach { it.teleport(away) shouldBe true }
            fun bars() = harness.audience.observations().filterIsInstance<PaperAudienceEffectObservation.ActionBar>()
            fun assertProgress(seconds: Int) {
                val messages = bars().associate { it.playerId to PlainTextComponentSerializer.plainText().serialize(it.message) }
                for (player in harness.players) {
                    val expected = if (player.uniqueId in team) seconds else 0
                    messages.getValue(player.uniqueId) shouldContain "$expected/5"
                }
                harness.audience.clear()
            }

            // Align to the regular HUD cadence without assuming how many admission ticks elapsed.
            harness.audience.clear()
            repeat(20) { if (bars().isEmpty()) paper.performTicks(1) }
            assertProgress(0)
            higher.teleport(center) shouldBe true
            paper.performTicks(20)
            assertProgress(1)
            higher.teleport(away) shouldBe true
            lower.teleport(center) shouldBe true
            paper.performTicks(20)
            assertProgress(2)
            paper.performTicks(59)
            harness.results.writes shouldHaveSize 0
            paper.performTicks(1)
            val result = harness.results.writes.single()
            result.winners shouldBe team.mapTo(mutableSetOf(), ::PlayerId)
            result.endReason shouldBe MatchEndReason.OBJECTIVE
        }
    }

    "hill capture ignores spectators and counts the first uncontested tick after arena exits" {
        withHillMatch(::ffaRoster) { paper, harness ->
            val world = harness.players.first().world
            val center = Location(world, 0.5, 80.0, 0.5)
            val outside = Location(world, 101.5, 80.0, 0.5)
            harness.players.forEachIndexed { index, player ->
                player.teleport(if (index < 2) center else Location(world, 10.5, 80.0, 0.5)) shouldBe true
            }
            paper.performTicks(5)
            val (first, holder, third) = harness.players
            first.teleport(outside) shouldBe true
            third.teleport(outside) shouldBe true
            paper.performTicks(1)
            first.gameMode shouldBe GameMode.SPECTATOR
            third.gameMode shouldBe GameMode.SPECTATOR
            requireNotNull(harness.manager.matchFor(holder)).activePlayers.size shouldBe 2
            first.teleport(center) shouldBe true
            paper.performTicks(98)
            harness.results.writes shouldHaveSize 0
            paper.performTicks(1)
            val result = harness.results.writes.single()
            result.winners shouldBe setOf(PlayerId(holder.uniqueId))
            result.endReason shouldBe MatchEndReason.OBJECTIVE
        }
    }
})

private fun withHillMatch(
    roster: (List<Player>) -> MultiplayerRoster,
    action: (MockBukkitTestRuntime, MultiplayerHarness) -> Unit,
) {
    MockBukkitTestRuntime.open().use { paper ->
        failOnUnsupportedMockBukkitOperation {
            multiplayerHarness(paper, configureArena = { plugin ->
                plugin.config.set("arenas.example.allowed-objectives", listOf("KING_OF_THE_HILL"))
            }).use { harness ->
                val base = roster(harness.players)
                val rules = base.rules.copy(
                    objective = DuelObjectiveType.KING_OF_THE_HILL,
                    modifiers = base.rules.modifiers.copy(kingOfTheHillCaptureSeconds = 5),
                )
                harness.startAndArrive(base.copy(rules = rules))
                action(paper, harness)
            }
        }
    }
}
