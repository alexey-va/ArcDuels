package ru.ruscrafting.duels.paper

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.TextComponent
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.TextColor
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import ru.arc.paper.menu.PaperDialogScreen
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation
import ru.ruscrafting.duels.domain.ArenaId
import ru.ruscrafting.duels.domain.ArenaSelection
import ru.ruscrafting.duels.domain.DuelRules
import ru.ruscrafting.duels.domain.InMemoryStatisticsRepository
import ru.ruscrafting.duels.domain.PlayerId
import ru.ruscrafting.duels.domain.ServerId
import ru.ruscrafting.duels.redis.ArenaChoice

@Suppress("DEPRECATION")
class DuelWagerGuiMockBukkitTest : StringSpec({
    "stake input accepts exact hundredths and rejects rounding signs exponents and overflow" {
        mapOf("0" to 0L, "0.00" to 0L, "0.01" to 1L, " 12,34 " to 1234L,
            "1.2" to 120L, "1000000.00" to 100_000_000L).forEach { (input, expected) ->
            parseDuelStakeMinor(input) shouldBe expected
        }
        listOf("", "-1", "+1", "NaN", "Infinity", "1e3", ".5", "1.", "1.234",
            "1,000,000", "1000000.01", "999999999999999999999999999999").forEach {
            parseDuelStakeMinor(it) shouldBe null
        }
    }

    "custom stake stays visible through arena, preset, combat, and duplicate submission" {
        withWagerGui { f ->
            val screens = linkedMapOf<String, PaperDialogScreen>()
            f.openRules()
            screens["rules"] = f.dialogs.screen
            f.body().contains("Без ставки") shouldBe true
            f.dialogs.registered("ranked") shouldBe false
            f.click("best_of")
            f.click("stake")
            screens["stake"] = f.dialogs.screen
            f.submit("12,34")
            screens["paid"] = f.dialogs.screen
            f.body().contains("12.34💰") shouldBe true
            f.body().contains("24.68💰") shouldBe true
            f.dialogs.screen.body.forEach { it.text.requireWhiteCoins() }
            f.click("combat")
            f.click("projectiles")
            screens["combat"] = f.dialogs.screen
            f.click("exit")
            repeat(3) {
                f.click("arenas")
                screens["arenas"] = f.dialogs.screen
                f.click("auto")
                f.dialogs.screen.id shouldBe "duels.rules"
            }
            f.body().contains("12.34💰") shouldBe true
            f.click("presets")
            f.click("save_1")
            screens["presets"] = f.dialogs.screen
            f.statistics.presets(PlayerId(f.player.uniqueId)).join().single().rules.stakeMinor shouldBe 1234L
            f.click("exit")
            f.click("stake")
            f.click("free")
            f.body().contains("Без ставки") shouldBe true
            f.click("presets")
            f.click("preset_1")
            screens["preset"] = f.dialogs.screen
            f.body().contains("12.34💰") shouldBe true
            f.click("apply")
            val stale = f.dialogs.key("send")
            f.click("send")
            f.dialogs.dispatch(f.player, stale)
            f.sent.single().stakeMinor shouldBe 1234L
            f.sent.single().bestOf shouldBe 3
            f.sent.single().modifiers.projectiles shouldBe false
            f.gui.activeConfigurationFlowCount() shouldBe 0
            f.gui.openChallenge(f.player, DuelTarget(f.target.uniqueId, f.target.name, ServerId("duels-1"), true))
            f.click("elimination")
            screens["loadouts"] = f.dialogs.screen
            f.dialogs.screen.buttons.size shouldBe 12
            f.click("next")
            screens["last_loadouts"] = f.dialogs.screen
            f.click("previous")
            f.click("kit_0")
            f.click("ranked")
            f.enterStake("1000000")
            screens["ranked_stake"] = f.dialogs.screen
            f.body().contains("2000000💰") shouldBe true
            f.arenas = (1..10).map {
                ArenaChoice(ArenaSelection(ServerId("spawn"), ArenaId("duel_$it")), "Колизей $it", it % 2 == 0, 0)
            }
            f.click("arenas")
            f.click("next")
            screens["middle_arenas"] = f.dialogs.screen
            f.click("arena_1")
            f.body().contains("Колизей 6") shouldBe true
            f.arenas = emptyList()
            f.click("send")
            f.sent.size shouldBe 1
            f.dialogs.registered("send") shouldBe false
            f.click("arenas")
            f.click("auto")
            f.dialogs.registered("send") shouldBe true
            exportScreens(screens, "duel-setup")
            screens.values.forEach(::assertArtwork)
        }
    }

    "invalid form input persists, Back keeps the previous stake and abandoned clicks are inert" {
        withWagerGui { f ->
            f.openRules()
            f.enterStake("10")
            f.click("stake")
            for (bad in listOf("", "1.234")) {
                f.submit(bad)
                f.dialogs.screen.inputs.single().initial shouldBe bad
                f.body().contains("Проверь сумму") shouldBe true
            }
            val stale = f.dialogs.key("submit")
            f.click("exit")
            f.body().contains("10💰") shouldBe true
            f.dialogs.dispatch(f.player, stale, mapOf("amount" to "99"))
            f.body().contains("10💰") shouldBe true
            f.click("stake")
            val abandoned = f.dialogs.key("submit")
            f.gui.openMain(f.player)
            f.dialogs.dispatch(f.player, abandoned, mapOf("amount" to "99"))
            f.dialogs.screen.id shouldBe "duels.main"
            f.gui.activeConfigurationFlowCount() shouldBe 0
            f.sent shouldBe emptyList()
        }
    }

    "a refused offer preserves the draft and allows exactly one successful retry" {
        withWagerGui { f ->
            f.player.gameMode = org.bukkit.GameMode.CREATIVE
            f.openRules("kit_0")
            f.click("best_of")
            f.enterStake("3.45")
            f.click("exit")
            f.click("kit_0")
            f.body().contains("3.45💰") shouldBe true
            f.rejection = Component.text("Player busy")
            val stale = f.dialogs.key("send")
            f.click("send")
            f.body().contains("Player busy") shouldBe true
            f.body().contains("3.45💰") shouldBe true
            f.gui.activeConfigurationFlowCount() shouldBe 1
            f.rejection = null
            f.dialogs.dispatch(f.player, stale)
            f.sent shouldBe emptyList()
            f.click("send")
            f.sent.single().stakeMinor shouldBe 345L
            f.sent.single().bestOf shouldBe 3
            f.gui.activeConfigurationFlowCount() shouldBe 0
        }
    }

    "provider loss at input or send allows an explicit switch to free play" {
        withWagerGui { f ->
            f.openRules()
            f.click("stake")
            f.available = false
            f.submit("100")
            f.body().contains("Ставки недоступны") shouldBe true
            f.available = true
            f.click("exit")
            f.body().contains("Без ставки") shouldBe true
            f.enterStake("0.01")
            f.available = false
            f.click("send")
            f.sent shouldBe emptyList()
            f.dialogs.registered("send") shouldBe false
            f.body().contains("Ставки недоступны") shouldBe true
            f.click("free")
            f.click("send")
            f.sent.single().stakeMinor shouldBe 0L
        }
    }

    "revoked access or a departed target prevents a previously approved challenge" {
        withWagerGui { f ->
            f.openRules("kit_0")
            f.click("ranked")
            f.dialogs.label("ranked").contains("✔") shouldBe true
            f.enterStake("12.34")
            f.player.addAttachment(f.plugin, "arcduels.use", false)
            f.click("send")
            f.sent shouldBe emptyList()
            f.dialogs.current(f.player) shouldBe null
        }
        withWagerGui { f ->
            f.openRules()
            f.target.disconnect()
            f.click("send")
            f.sent shouldBe emptyList()
            f.body().contains("недоступен") shouldBe true
            f.dialogs.registered("send") shouldBe false
        }
    }

    "preset replace and delete each resolve once and return to the same draft" {
        withWagerGui { f ->
            f.openRules("kit_0")
            f.click("presets")
            f.click("save_3")
            f.click("exit")
            f.click("ranked")
            f.click("presets")
            f.click("preset_3")
            f.click("replace")
            f.statistics.presets(PlayerId(f.player.uniqueId)).join().single().rules.ranked shouldBe true
            f.click("preset_3")
            val old = f.dialogs.key("delete")
            f.click("delete")
            f.click("save_3")
            f.dialogs.dispatch(f.player, old)
            f.statistics.presets(PlayerId(f.player.uniqueId)).join().single().slot shouldBe 3
            f.click("exit")
            f.dialogs.screen.id shouldBe "duels.rules"
            f.click("exit")
            f.dialogs.screen.id shouldBe "duels.loadouts"
        }
    }

    "both locales show exact stake pot and receipt amounts with white coin glyphs" {
        withWagerGui { fixture ->
            for (language in listOf("ru", "en")) {
                val offer = fixture.locales.componentForLanguage(language, "wager.offer",
                    LocaleService.component("stake", wagerAmountComponent(1234)),
                    LocaleService.component("pot", wagerAmountComponent(2468)))
                offer.plain().contains("12.34💰") shouldBe true
                offer.plain().contains("24.68💰") shouldBe true
                offer.requireWhiteCoins()
                for (key in listOf("wager.paid", "wager.refunded")) {
                    val receipt = fixture.locales.componentForLanguage(language, key,
                        LocaleService.component("amount", wagerAmountComponent(200_000_000)))
                    receipt.plain().contains("2000000💰") shouldBe true
                    receipt.requireWhiteCoins()
                }
                val input = fixture.locales.componentForLanguage(language, "dialog.setup.range",
                    LocaleService.component("maximum", wagerAmountComponent(100_000_000)))
                input.requireWhiteCoins()
                input.plain().contains("1000000💰") shouldBe true
            }
        }
    }
})

@Suppress("DEPRECATION")
private class WagerGuiFixture(val paper: MockBukkitTestRuntime, val plugin: ArcDuelsPlugin) {
    val player = paper.server.addPlayer("StakeOwner")
    val target = paper.server.addPlayer("StakeOpponent")
    val statistics = InMemoryStatisticsRepository()
    val locales = LocaleService.load(plugin)
    val sent = mutableListOf<DuelRules>()
    var available = true
    var arenas = emptyList<ArenaChoice>()
    var rejection: Component? = null
    val gui = DuelGuiService(
        plugin = plugin,
        kits = KitRegistry.load(plugin),
        statistics = statistics,
        presets = statistics,
        sessions = mockk(relaxed = true),
        locales = locales,
        admin = mockk(relaxed = true),
        targets = DuelTargetDirectory(plugin, ServerId("duels-1"), null),
        challengeAction = { _, _, rules, _ ->
            if (rejection == null) sent += rules
            rejection
        },
        wagersAvailable = { available },
        arenaChoices = { arenas },
    )

    val dialogs = DuelDialogFixture(gui)

    fun openRules(choice: String = "own") {
        gui.openChallenge(player, DuelTarget(target.uniqueId, target.name, ServerId("duels-1"), true))
        click("elimination")
        click(choice)
        dialogs.screen.id shouldBe "duels.rules"
    }

    fun click(id: String) = dialogs.click(player, id)

    fun body() = dialogs.screen.body.joinToString("\n") { it.text.caption() }

    fun enterStake(value: String) {
        click("stake")
        submit(value)
    }

    fun submit(value: String) = dialogs.click(player, "submit", mapOf("amount" to value))
}

private fun withWagerGui(block: (WagerGuiFixture) -> Unit) {
    MockBukkitTestRuntime.open().use { paper ->
        failOnUnsupportedMockBukkitOperation {
            val fixture = WagerGuiFixture(paper, paper.loadReadyDuelsPlugin())
            fixture.gui.use { block(fixture) }
        }
    }
}

private fun Component.plain(): String = PlainTextComponentSerializer.plainText().serialize(this)

private fun Component.requireWhiteCoins(inheritedColor: TextColor? = null) {
    val effectiveColor = color() ?: inheritedColor
    if (this is TextComponent && content().contains("💰")) effectiveColor shouldBe NamedTextColor.WHITE
    children().forEach { it.requireWhiteCoins(effectiveColor) }
}
