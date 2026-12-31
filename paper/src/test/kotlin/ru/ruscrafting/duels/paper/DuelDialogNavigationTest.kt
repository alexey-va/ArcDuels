package ru.ruscrafting.duels.paper

import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import net.kyori.adventure.key.Key
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.ComponentIteratorType
import net.kyori.adventure.text.TextComponent
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer
import ru.arc.paper.menu.PaperDialogActionId
import ru.arc.paper.menu.PaperDialogButton
import ru.arc.paper.menu.PaperDialogRuntime
import ru.arc.paper.menu.PaperDialogScreen
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.nio.file.Files
import java.nio.file.Path

@Suppress("DEPRECATION")
class DuelDialogNavigationTest : StringSpec({
    "an Activities click preserves actual history and a direct command closes without inventing a parent" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadReadyDuelsPlugin()
            val player = paper.addReadyDuelsPlayer(plugin, "DuelViewer")
            val dialogs = DuelDialogFixture(plugin)
            val screens = linkedMapOf<String, PaperDialogScreen>()
            val parent = paper.createSimplePlugin("Activities")
            PaperDialogRuntime(parent).use { activities ->
                val visits = DuelDialogFixture(activities)
                val entry = PaperDialogButton(PaperDialogActionId.of("duels"), Component.text("Дуэли")) {
                    player.performCommand("duel") shouldBe true
                }
                activities.openRoot(player, PaperDialogScreen(Component.text("Активности"), buttons = listOf(entry), id = "help.activities"))
                visits.click(player, "duels")
                dialogs.screen.id shouldBe "duels.main"
                dialogs.screen.exitButton!!.label.caption() shouldBe "‹ Назад"
                dialogs.screen.exitButton!!.closeDialogBeforeAction shouldBe false
                screens["duels"] = dialogs.screen
                dialogs.registered("fill_end") shouldBe false
                val count = dialogs.shows
                dialogs.dispatch(player, dialogs.key("fill_end"))
                dialogs.shows shouldBe count
                val stale = dialogs.key("help")
                dialogs.click(player, "challenge")
                dialogs.screen.id shouldBe "duels.targets"
                dialogs.screen.buttons.isEmpty() shouldBe true
                screens["empty"] = dialogs.screen
                dialogs.dispatch(player, stale)
                dialogs.screen.id shouldBe "duels.targets"
                dialogs.click(player, "exit")
                val target = paper.addReadyDuelsPlayer(plugin, "WWWWWWWWWWWWWWWW")
                repeat(3) {
                    dialogs.click(player, "challenge")
                    screens["targets"] = dialogs.screen
                    dialogs.click(player, "target_0")
                    dialogs.screen.id shouldBe "duels.objectives"
                    screens["objectives"] = dialogs.screen
                    dialogs.click(player, "exit")
                    dialogs.screen.id shouldBe "duels.targets"
                    dialogs.click(player, "exit")
                    dialogs.screen.id shouldBe "duels.main"
                }
                repeat(12) { paper.addReadyDuelsPlayer(plugin, "Rival$it") }
                dialogs.click(player, "challenge")
                screens["first_targets"] = dialogs.screen
                dialogs.screen.buttons.count { it.id.value.startsWith("target_") } shouldBe 12
                dialogs.click(player, "next")
                screens["last_targets"] = dialogs.screen
                dialogs.label("target_0") shouldBe target.name
                dialogs.registered("fill_content") shouldBe false
                dialogs.registered("fill_end") shouldBe false
                dialogs.click(player, "previous")
                dialogs.click(player, "exit")
                dialogs.screen.id shouldBe "duels.main"
                for (id in listOf("modes", "help", "stats", "leaderboard")) {
                    dialogs.click(player, id)
                    dialogs.screen.id shouldBe "duels.$id"
                    screens[id] = dialogs.screen
                    if (id == "stats") {
                        dialogs.click(player, "history")
                        dialogs.screen.id shouldBe "duels.history"
                        dialogs.click(player, "exit")
                        dialogs.screen.id shouldBe "duels.stats"
                    }
                    dialogs.click(player, "exit")
                    dialogs.screen.id shouldBe "duels.main"
                }
                dialogs.click(player, "kits")
                dialogs.screen.id shouldBe "duels.kits"
                screens["kits"] = dialogs.screen
                dialogs.click(player, "next")
                screens["last_kits"] = dialogs.screen
                dialogs.click(player, "kit_0")
                screens["kit"] = dialogs.screen
                dialogs.click(player, "exit")
                dialogs.screen.title shouldBe screens.getValue("last_kits").title
                dialogs.click(player, "exit")
                dialogs.screen.id shouldBe "duels.main"
                dialogs.click(player, "exit")
                visits.shows shouldBe 2
                player.performCommand("duel") shouldBe true
                dialogs.screen.exitButton!!.label.caption() shouldBe "Закрыть"
                dialogs.screen.exitButton!!.closeDialogBeforeAction shouldBe true
                screens["direct"] = dialogs.screen
                player.isOp = true
                player.performCommand("duels") shouldBe true
                dialogs.screen.buttons.last().id.value shouldBe "admin"
                screens["admin"] = dialogs.screen
                player.isOp = false
                dialogs.click(player, "admin")
                dialogs.registered("admin") shouldBe false
                player.performCommand("duel ${target.name}") shouldBe true
                dialogs.screen.id shouldBe "duels.objectives"
                dialogs.screen.exitButton!!.label.caption() shouldBe "Закрыть"
                target.disconnect()
                dialogs.click(player, "elimination")
                dialogs.screen.buttons.size shouldBe 0

                plugin.config.set("locale.default", "en")
                plugin.saveConfig()
                plugin.reloadConfiguration().getOrThrow()
                player.performCommand("duel") shouldBe true
                screens["duels_en"] = dialogs.screen
                dialogs.click(player, "help")
                screens["help_en"] = dialogs.screen
                dialogs.screen.exitButton!!.label.caption() shouldBe "‹ Back"
                for (id in listOf("help", "help_en")) {
                    val lines = screens.getValue(id).body.single().text.caption().lines()
                    lines.single { "/duel leave" in it }.trimStart().startsWith("/duel leave") shouldBe true
                }
            }
            screens.values.forEach(::assertArtwork)
            exportScreens(screens)
        }
    }
})

internal fun assertArtwork(screen: PaperDialogScreen) {
    screen.buttons.size % screen.columns shouldBe 0
    screen.buttons.forEach { button ->
        val text = button.label.iterable(ComponentIteratorType.DEPTH_FIRST).filterIsInstance<TextComponent>()
        if (button.id.value.startsWith("fill_")) {
            text.any { it.font() == Key.key("arc:dialog_ui") && it.content().contains(Character.toString(0xF9091)) } shouldBe true
            button.tooltip shouldBe Component.empty()
        } else {
            check(text.count { it.font() == Key.key("arc:dialog_button_icons") && it.content().isNotEmpty() } == 1) {
                "Missing pack icon on ${screen.id}/${button.id.value} (${button.label.caption()})"
            }
        }
        (button.width * screen.columns + 2 * (screen.columns - 1) <= 300) shouldBe true
    }
}

internal fun exportScreens(screens: Map<String, PaperDialogScreen>, folder: String = "duel-dialogs") {
    val directory = Path.of("build/reports", folder)
    Files.createDirectories(directory)
    val legacy = LegacyComponentSerializer.builder().character('&').hexColors().build()
    val json = GsonComponentSerializer.gson()
    fun export(file: String, encode: (Component) -> Any) {
        fun button(item: PaperDialogButton) = mapOf("id" to item.id.value, "text" to encode(item.label),
            "tooltip" to encode(item.tooltip), "width" to item.width)
        val states = screens.mapValues { (_, screen) -> mapOf(
            "title" to encode(screen.title), "columns" to screen.columns,
            "body" to screen.body.map { mapOf("text" to encode(it.text), "width" to it.width) },
            "inputs" to screen.inputs.map { mapOf("label" to encode(it.label), "initial" to it.initial, "width" to it.width) },
            "buttons" to screen.buttons.map(::button), "exit" to screen.exitButton?.let(::button),
        ) }
        Files.writeString(directory.resolve(file), GsonBuilder().disableHtmlEscaping().create().toJson(states))
    }
    export("content.json", legacy::serialize)
    export("components.json") { JsonParser.parseString(json.serialize(it)) }
}
