package ru.ruscrafting.duels.paper

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import ru.arc.paper.menu.PaperDialogScreen
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation
import java.util.Locale
import java.util.UUID

class MultiplayerDialogNavigationTest : StringSpec({
    "native group visits preserve selection, pin the draft and consume only the viewer's live actions" {
        MockBukkitTestRuntime.open().use { paper ->
            failOnUnsupportedMockBukkitOperation {
                val names = listOf("Host", "Alpha", "Bravo", "WWWWWWWWWWWWWWWW")
                multiplayerHarness(paper, names).use { harness ->
                    val screens = linkedMapOf<String, PaperDialogScreen>()
                    harness.plugin.config.set("server-display-names.group-test", harness.plugin.config.get("server-display-names.survival"))
                    val gui = harness.registerGui()
                    val (host, alpha, bravo) = harness.players
                    harness.players.forEach { it.setLocale(Locale.forLanguageTag("ru")) }
                    gui.open(host)
                    screens["group"] = harness.screen(host)
                    val setup = listOf("players", "layout", "objective", "equipment")
                    harness.screen(host).buttons.map { it.id.value } shouldBe setup + listOf("fill_invite", "fill_roster")
                    harness.dialogs.registered("fill_invite") shouldBe false
                    harness.dialogs.registered("fill_roster") shouldBe false
                    gui.activeFlowCount() shouldBe 1
                    harness.click(host, "players")
                    gui.activeFlowCount() shouldBe 1
                    val stale = harness.dialogs.key(host, "player_1")
                    harness.click(host, "player_0")
                    harness.dialogs.dispatch(host, stale)
                    harness.dialogs.label("player_1") shouldBe "Bravo"
                    harness.click(host, "player_2")
                    screens["group_players"] = harness.screen(host)
                    harness.click(host, "player_2", "player_1", "exit")
                    repeat(3) {
                        harness.click(host, "layout")
                        screens["group_layout"] = harness.screen(host)
                        harness.click(host, "three_teams", "objective")
                        screens["group_modes"] = harness.screen(host)
                        harness.click(host, "exit", "equipment", "per_player", "per_player")
                        screens["group_policy"] = harness.screen(host)
                        harness.click(host, "kits")
                        screens["group_kits"] = harness.screen(host)
                        if (harness.has(host, "next")) {
                            harness.click(host, "next")
                            screens["group_kits_last"] = harness.screen(host)
                            harness.click(host, "previous")
                        }
                        harness.click(host, "kit_1")
                        harness.screen(host).id shouldBe "duels.group"
                    }
                    screens["group_ready"] = harness.screen(host)
                    harness.screen(host).buttons.map { it.id.value } shouldBe setup + listOf("invite", "roster")
                    harness.click(host, "roster")
                    screens["group_roster"] = harness.screen(host)
                    harness.click(host, "exit", "invite")
                    screens["group_lobby"] = harness.screen(host)
                    val id = UUID.fromString(requireNotNull(alpha.nextComponentMessage()).runCommands()
                        .first { it.startsWith("/duel group open ") }.substringAfterLast(' '))
                    gui.openInvitation(alpha, id)
                    gui.openInvitation(bravo, id)
                    screens["group_invitation"] = harness.screen(alpha)
                    val accept = harness.dialogs.key(alpha, "accept")
                    harness.dialogs.dispatch(bravo, accept)
                    harness.has(bravo, "accept") shouldBe true
                    harness.click(bravo, "kits")
                    harness.click(host, "roster")
                    harness.click(alpha, "accept")
                    harness.dialogs.dispatch(alpha, accept)
                    harness.has(alpha, "accept") shouldBe false
                    harness.screen(bravo).id shouldBe "duels.group_kits"
                    harness.screen(host).id shouldBe "duels.group_roster"
                    repeat(3) { harness.click(host, "refresh") }
                    screens["group_replies"] = harness.screen(host)
                    screens["group_joined"] = harness.screen(alpha)
                    harness.click(host, "exit")
                    harness.body(host).contains("2 / 3") shouldBe true
                    harness.click(host, "cancel")
                    harness.dialogs.current(bravo) shouldBe null
                    gui.activeFlowCount() shouldBe 0
                    gui.close()
                    exportScreens(screens, "group-dialogs")
                    screens.values.forEach(::assertArtwork)
                }
            }
        }
    }

    "players answering simultaneously keep their own buttons while a dismissed host stays out of the lobby" {
        MockBukkitTestRuntime.open().use { paper ->
            failOnUnsupportedMockBukkitOperation {
                multiplayerHarness(paper, listOf("Host", "Alpha", "Bravo", "Charlie")).use { harness ->
                    val gui = harness.registerGui()
                    val (host, alpha, bravo, charlie) = harness.players
                    gui.open(host)
                    harness.click(host, "players", "player_0", "player_1", "player_2", "exit", "invite", "exit")
                    gui.activeFlowCount() shouldBe 1
                    harness.dialogs.current(host) shouldBe null
                    gui.open(alpha)
                    gui.open(bravo)
                    gui.open(charlie)
                    val accept = harness.dialogs.key(bravo, "accept")
                    val decline = harness.dialogs.key(charlie, "decline")
                    harness.click(alpha, "accept")
                    harness.dialogs.dispatch(bravo, accept)
                    harness.has(bravo, "leave") shouldBe true
                    harness.dialogs.current(host) shouldBe null
                    harness.dialogs.dispatch(charlie, decline)
                    gui.activeFlowCount() shouldBe 0
                    harness.players.forEach { harness.dialogs.current(it) shouldBe null }
                    gui.close()
                }
            }
        }
    }

    "another reply preserves the host cancel, participant leave and roster back already sent by clients" {
        MockBukkitTestRuntime.open().use { paper ->
            failOnUnsupportedMockBukkitOperation {
                multiplayerHarness(paper, listOf("Host", "Alpha", "Bravo", "Charlie")).use { harness ->
                    val gui = harness.registerGui()
                    val (host, alpha, bravo, charlie) = harness.players
                    for ((viewer, action) in listOf(host to "cancel", alpha to "leave")) {
                        gui.open(host)
                        harness.click(host, "players", "player_0", "player_1", "player_2", "exit", "invite")
                        gui.open(alpha)
                        gui.open(bravo)
                        gui.open(charlie)
                        harness.click(alpha, "accept")
                        harness.click(charlie, "roster")
                        val cancel = harness.dialogs.key(viewer, action)
                        val back = harness.dialogs.key(charlie, "exit")
                        harness.click(bravo, "accept")
                        harness.dialogs.dispatch(charlie, back)
                        harness.has(charlie, "accept") shouldBe true
                        harness.dialogs.dispatch(viewer, cancel)
                        gui.activeFlowCount() shouldBe 0
                        harness.players.forEach { harness.dialogs.current(it) shouldBe null }
                    }
                    gui.close()
                }
            }
        }
    }

    "a received invitation supersedes a draft before an old send button can create a second lobby" {
        MockBukkitTestRuntime.open().use { paper ->
            failOnUnsupportedMockBukkitOperation {
                multiplayerHarness(paper, listOf("Host", "Alpha", "Bravo", "Charlie", "Delta")).use { harness ->
                    val gui = harness.registerGui()
                    val (host, alpha, bravo, charlie, delta) = harness.players
                    gui.open(alpha)
                    harness.click(alpha, "players", "player_1", "player_2", "exit")
                    val stale = harness.dialogs.key(alpha, "invite")
                    gui.open(host)
                    harness.invitePair(host)
                    harness.dialogs.dispatch(alpha, stale)
                    harness.has(alpha, "accept") shouldBe true
                    gui.activeFlowCount() shouldBe 1
                    charlie.nextComponentMessage() shouldBe null
                    delta.nextComponentMessage() shouldBe null
                    harness.click(alpha, "decline")
                    gui.activeFlowCount() shouldBe 0
                    gui.open(bravo)
                    harness.has(bravo, "players") shouldBe true
                    gui.close()
                }
            }
        }
    }
})
