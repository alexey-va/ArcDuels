package ru.ruscrafting.duels.paper

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.mockbukkit.mockbukkit.entity.PlayerMock
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation
import java.util.Locale
import java.util.UUID

class MultiplayerLobbyRaceMockBukkitTest : StringSpec({
    "host quit invalidates every invitation and immediately releases invitees" {
        MockBukkitTestRuntime.open().use { paper ->
            failOnUnsupportedMockBukkitOperation {
                multiplayerHarness(paper, listOf("GroupHost", "Alpha", "Bravo")).use { harness ->
                    val gui = harness.registerGui()
                    val host = harness.players[0].apply { setLocale(Locale.ENGLISH) }
                    val alpha = harness.players[1]
                    val bravo = harness.players[2]

                    gui.open(host)
                    harness.invitePair(host)
                    val lobbyId = alpha.takeInvitationLobbyId()
                    bravo.takeInvitationLobbyId() shouldBe lobbyId

                    host.disconnect() shouldBe true
                    listOf(alpha, bravo).forEach { invitee ->
                        gui.openInvitation(invitee, lobbyId)
                        harness.dialogs.current(invitee) shouldBe null
                        gui.open(invitee)
                        harness.has(invitee, "players") shouldBe true
                    }
                    gui.close()
                }
            }
        }
    }

    "offline selection is pruned while the remaining draft survives and can invite a replacement" {
        MockBukkitTestRuntime.open().use { paper ->
            failOnUnsupportedMockBukkitOperation {
                multiplayerHarness(paper, listOf("GroupHost", "Alpha", "Bravo", "Charlie")).use { harness ->
                    val gui = harness.registerGui()
                    val host = harness.players[0].apply { setLocale(Locale.ENGLISH) }
                    val alpha = harness.players[1]
                    val bravo = harness.players[2]
                    val charlie = harness.players[3]

                    gui.open(host)
                    harness.click(host, "players", "player_0", "player_1", "exit")
                    alpha.disconnect() shouldBe true
                    harness.click(host, "invite")
                    harness.body(host).contains("roster changed") shouldBe true
                    harness.has(host, "invite") shouldBe false
                    harness.click(host, "players")
                    harness.dialogs.label("player_0") shouldBe "✔ Bravo"
                    harness.dialogs.label("player_1") shouldBe "Charlie"
                    harness.click(host, "player_1", "exit", "invite")

                    val lobbyId = bravo.takeInvitationLobbyId()
                    charlie.takeInvitationLobbyId() shouldBe lobbyId
                    harness.has(host, "cancel") shouldBe true
                    gui.close()
                }
            }
        }
    }
})

private fun PlayerMock.takeInvitationLobbyId(): UUID =
    UUID.fromString(
        requireNotNull(nextComponentMessage()).runCommands()
            .first { it.startsWith("/duel group open ") }
            .substringAfterLast(' '),
    )
