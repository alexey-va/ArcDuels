package ru.ruscrafting.duels.paper

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.configuration.file.YamlConfiguration
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation
import ru.ruscrafting.duels.domain.DuelMode
import ru.ruscrafting.duels.domain.DuelPresetRepository
import ru.ruscrafting.duels.domain.InMemoryStatisticsRepository
import ru.ruscrafting.duels.domain.KitId
import ru.ruscrafting.duels.domain.LeaderboardEntry
import ru.ruscrafting.duels.domain.MatchId
import ru.ruscrafting.duels.domain.MatchOutcome
import ru.ruscrafting.duels.domain.PlayerId
import ru.ruscrafting.duels.domain.ServerId
import ru.ruscrafting.duels.domain.StatisticsRepository
import java.io.File
import java.time.Instant
import java.util.concurrent.CompletableFuture

@Suppress("DEPRECATION")
class ArcDuelsGuiLiveConfigMockBukkitTest : StringSpec({
    "leaderboard and history queries use the current live limit generation" {
        withGuiPlugin { paper, plugin ->
            val leaderboardLimits = mutableListOf<Int>()
            val historyLimits = mutableListOf<Int>()
            val statistics = mockk<StatisticsRepository>()
            every { statistics.leaderboard(any()) } answers {
                leaderboardLimits += firstArg<Int>()
                CompletableFuture.completedFuture(emptyList())
            }
            every { statistics.recentMatches(any(), any()) } answers {
                historyLimits += secondArg<Int>()
                CompletableFuture.completedFuture(emptyList())
            }
            val gui = guiFixture(plugin, statistics).gui
            DuelDialogFixture(gui)
            val player = paper.server.addPlayer("LiveQueryViewer")

            gui.openLeaderboard(player)
            gui.openHistory(player)

            editGuiConfig(plugin) {
                set("gui.leaderboard-limit", 2)
                set("gui.history-limit", 3)
            }
            plugin.reloadConfiguration().getOrThrow()
            gui.openLeaderboard(player)
            gui.openHistory(player)

            leaderboardLimits shouldBe listOf(100, 2)
            historyLimits shouldBe listOf(100, 3)
        }
    }

    "Back dismisses a pending leaderboard and retry starts a fresh read" {
        withGuiPlugin { paper, plugin ->
            val statistics = mockk<StatisticsRepository>()
            val pending = CompletableFuture<List<LeaderboardEntry>>()
            every { statistics.leaderboard(any()) } returnsMany listOf(
                pending, CompletableFuture.failedFuture(IllegalStateException("offline")),
                CompletableFuture.completedFuture(emptyList()),
            )
            val gui = guiFixture(plugin, statistics).gui
            val dialogs = DuelDialogFixture(gui)
            val player = paper.addReadyDuelsPlayer(plugin, "ResultsViewer")
            gui.openMain(player)
            dialogs.click(player, "leaderboard")
            dialogs.screen.id shouldBe "duels.leaderboard"
            dialogs.click(player, "exit")
            val shown = dialogs.shows
            pending.complete(emptyList())
            paper.performTicks(2)
            dialogs.shows shouldBe shown
            dialogs.screen.id shouldBe "duels.main"
            dialogs.click(player, "leaderboard")
            dialogs.click(player, "retry")
            dialogs.registered("retry") shouldBe false
            dialogs.click(player, "exit")
            dialogs.screen.id shouldBe "duels.main"
            verify(exactly = 3) { statistics.leaderboard(any()) }
            gui.close()
        }
    }

    "paged results retain the chosen page and exact historical stake on a visit to an opponent" {
        withGuiPlugin { paper, plugin ->
            val statistics = InMemoryStatisticsRepository()
            val player = paper.addReadyDuelsPlayer(plugin, "ResultsViewer")
            val self = PlayerId(player.uniqueId)
            statistics.rememberPlayerName(self, player.name).join()
            repeat(12) { index ->
                val rival = paper.addReadyDuelsPlayer(plugin, if (index == 11) "WWWWWWWWWWWWWWWW" else "Fighter$index")
                val id = PlayerId(rival.uniqueId)
                statistics.rememberPlayerName(id, rival.name).join()
                statistics.record(MatchOutcome(
                    MatchId.random(), self, id, DuelMode.KIT, KitId("classic"), false,
                    ServerId("spawn"), Instant.parse("2026-12-30T08:00:00Z").plusSeconds(index.toLong()), stakeMinor = 1234L,
                )).join()
            }
            val gui = guiFixture(plugin, statistics).gui
            val dialogs = DuelDialogFixture(gui)
            gui.openMain(player)
            dialogs.click(player, "leaderboard")
            val first = dialogs.screen
            // Eight players, one heading and the two panel edges, with no wrapped words.
            first.body.last().text.caption().lines().size shouldBe 11
            dialogs.click(player, "next")
            val last = dialogs.screen
            last.body.last().text.caption().lines().size shouldBe 8
            dialogs.click(player, "exit")
            dialogs.screen.id shouldBe "duels.main"
            dialogs.click(player, "stats")
            dialogs.click(player, "history")
            val history = dialogs.screen
            history.buttons.first().tooltip.caption().contains("12.34") shouldBe true
            dialogs.click(player, "next")
            val middle = dialogs.screen
            dialogs.click(player, "match_0")
            val opponent = dialogs.screen
            opponent.id shouldBe "duels.opponent"
            dialogs.click(player, "exit")
            dialogs.screen.title shouldBe middle.title
            dialogs.click(player, "exit")
            dialogs.screen.id shouldBe "duels.stats"
            val screens = mapOf("leaders" to first, "last_leaders" to last, "history" to history,
                "middle_history" to middle, "opponent" to opponent)
            screens.values.forEach(::assertArtwork)
            exportScreens(screens, "duel-results")
            gui.close()
        }
    }

    "dismissed arena form ignores a late submission after reload and a fresh command" {
        withGuiPlugin { paper, plugin ->
            val fixture = guiFixture(plugin, mockk(relaxed = true))
            val dialogs = DuelDialogFixture(fixture.gui)
            val player = paper.server.addPlayer("FormAdmin").apply { isOp = true }
            fixture.gui.openAdmin(player)
            dialogs.click(player, "create")
            val old = dialogs.key("submit")
            plugin.reloadConfiguration().getOrThrow()
            fixture.gui.openMain(player)
            dialogs.dispatch(player, old, mapOf("arena" to "abandoned"))
            dialogs.screen.id shouldBe "duels.main"
            verify(exactly = 0) { fixture.admin.execute(player, any(), any()) }
            fixture.gui.close()
        }
    }
})

private data class GuiFixture(
    val gui: DuelGuiService,
    val admin: DuelAdminCommand,
)

private fun guiFixture(
    plugin: ArcDuelsPlugin,
    statistics: StatisticsRepository,
): GuiFixture {
    val admin = mockk<DuelAdminCommand>(relaxed = true)
    val gui =
        DuelGuiService(
            plugin = plugin,
            kits = KitRegistry.load(plugin),
            statistics = statistics,
            presets = mockk<DuelPresetRepository>(relaxed = true),
            sessions = mockk(relaxed = true),
            locales = LocaleService.load(plugin),
            admin = admin,
            targets = DuelTargetDirectory(plugin, ServerId("duels-1"), null),
            challengeAction = { _, _, _, _ -> null },
            runtimeSettings = plugin::currentRuntimeSettings,
        )
    return GuiFixture(gui, admin)
}

private fun editGuiConfig(
    plugin: ArcDuelsPlugin,
    edit: YamlConfiguration.() -> Unit,
) {
    val file = File(plugin.dataFolder, "config.yml")
    val configuration = YamlConfiguration().apply { load(file) }
    configuration.edit()
    configuration.save(file)
}

private fun withGuiPlugin(block: (MockBukkitTestRuntime, ArcDuelsPlugin) -> Unit) {
    MockBukkitTestRuntime.open().use { paper ->
        failOnUnsupportedMockBukkitOperation {
            block(paper, paper.loadReadyDuelsPlugin())
        }
    }
}
