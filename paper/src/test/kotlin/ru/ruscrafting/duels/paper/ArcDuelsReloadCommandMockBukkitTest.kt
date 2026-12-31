package ru.ruscrafting.duels.paper

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.configuration.file.YamlConfiguration
import org.mockbukkit.mockbukkit.entity.PlayerMock
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation
import java.io.File

@Suppress("DEPRECATION")
class ArcDuelsReloadCommandMockBukkitTest : StringSpec({
    "top-level command and legacy arena alias execute the same live reloader" {
        withReloadCommandPlugin { paper, plugin ->
            val admin = paper.addReadyDuelsPlayer(plugin, "ReloadAdmin")
            admin.isOp = true
            admin.setLocale(java.util.Locale.forLanguageTag("ru-RU"))

            admin.performCommand("duel admin reload") shouldBe true
            plugin.currentConfigGeneration() shouldBe 1L
            paper.awaitDuelsAdminIdle(plugin)
            plugin.currentConfigGeneration() shouldBe 2L
            admin.drainPlainMessages().single().contains("Конфигурация v2 применена") shouldBe true

            admin.performCommand("duel admin arena reload") shouldBe true
            paper.awaitDuelsAdminIdle(plugin)
            plugin.currentConfigGeneration() shouldBe 3L
            admin.drainPlainMessages().single().contains("Конфигурация v3 применена") shouldBe true

            val player = paper.addReadyDuelsPlayer(plugin, "NoReloadPerm")
            player.setLocale(java.util.Locale.forLanguageTag("ru-RU"))
            val beforeDenied = plugin.currentConfigGeneration()
            player.performCommand("duel admin reload") shouldBe true
            plugin.currentConfigGeneration() shouldBe beforeDenied
            player.drainPlainMessages().single().contains("arcduels.admin") shouldBe true
        }
    }

    "rejected command reload sends one last-good error and a revoked GUI permission sends one denial" {
        withReloadCommandPlugin { paper, plugin ->
            val admin = paper.addReadyDuelsPlayer(plugin, "ReloadRaceAdmin")
            admin.isOp = true
            admin.setLocale(java.util.Locale.forLanguageTag("ru-RU"))
            editCommandConfig(plugin) { set("countdown-seconds", 99) }

            admin.performCommand("duel admin reload") shouldBe true
            paper.awaitDuelsAdminIdle(plugin)
            plugin.currentConfigGeneration() shouldBe 1L
            val rejected = admin.drainPlainMessages()
            rejected.size shouldBe 1
            rejected.single().contains("версия v1 осталась активной") shouldBe true

            // Repair the file so only the permission race is under test.
            editCommandConfig(plugin) { set("countdown-seconds", 3) }
            val dialogs = DuelDialogFixture(plugin)
            admin.performCommand("duel") shouldBe true
            dialogs.click(admin, "admin")
            admin.drainPlainMessages()
            admin.isOp = false
            dialogs.click(admin, "reload")

            val denied = admin.drainPlainMessages()
            denied.size shouldBe 1
            denied.single().contains("arcduels.admin") shouldBe true
            dialogs.current(admin) shouldBe null
            plugin.currentConfigGeneration() shouldBe 1L
        }
    }

    "admin reload button restores the refreshed panel only while its viewer stays" {
        withReloadCommandPlugin { paper, plugin ->
            val admin = paper.addReadyDuelsPlayer(plugin, "ReloadMenuAdmin")
            admin.isOp = true
            val dialogs = DuelDialogFixture(plugin)
            admin.performCommand("duel admin") shouldBe true
            val original = dialogs.key("reload")
            dialogs.click(admin, "reload")
            dialogs.screen.buttons.isEmpty() shouldBe true

            paper.awaitDuelsAdminIdle(plugin)
            plugin.currentConfigGeneration() shouldBe 2L
            dialogs.current(admin)?.id shouldBe "duels.admin"
            dialogs.registered("reload") shouldBe true
            (dialogs.key("reload") == original) shouldBe false

            dialogs.click(admin, "reload")
            dialogs.click(admin, "exit")
            val dismissed = dialogs.shows
            paper.awaitDuelsAdminIdle(plugin)
            plugin.currentConfigGeneration() shouldBe 3L
            dialogs.current(admin) shouldBe null
            dialogs.shows shouldBe dismissed

            admin.performCommand("duel") shouldBe true
            dialogs.click(admin, "admin")
            dialogs.click(admin, "reload")
            dialogs.click(admin, "exit")
            dialogs.click(admin, "help")
            paper.awaitDuelsAdminIdle(plugin)
            plugin.currentConfigGeneration() shouldBe 4L
            dialogs.current(admin)?.id shouldBe "duels.help"
        }
    }

    "only local console sees diagnostics on aliases while admin retains the panel and console gets actions" {
        withReloadCommandPlugin { paper, plugin ->
            val console = paper.server.consoleSender
            val plain = PlainTextComponentSerializer.plainText()
            val command = requireNotNull(plugin.getCommand("duel"))
            while (console.nextComponentMessage() != null) Unit
            command.execute(console, "duel", arrayOf("admin")) shouldBe true
            plain.serialize(requireNotNull(console.nextComponentMessage())).contains("ArcDuels") shouldBe true
            plain.serialize(requireNotNull(console.nextComponentMessage())).contains("/duel admin arena list") shouldBe true
            command.tabComplete(console, "duel", arrayOf("de")) shouldBe listOf("debug")
            command.tabComplete(console, "duel", arrayOf("debug", "")) shouldBe listOf("arena", "player", "server")
            paper.server.dispatchCommand(console, "duels DeBuG") shouldBe true
            val snapshot = plain.serialize(requireNotNull(console.nextComponentMessage()))
            for (field in listOf("ARCDUELS_DEBUG kind=server", "version=", "queue=0", "recoveries=0", "ready=true",
                "redis=disabled", "rollback_ready=true", "multiplayer=0", "catalogs_deferred=false")) {
                snapshot.contains(field) shouldBe true
            }
            val player = paper.addReadyDuelsPlayer(plugin, "RoutingAdmin")
            for (op in listOf(false, true)) {
                player.isOp = op
                player.drainPlainMessages()
                command.tabComplete(player, "duels", arrayOf("de")) shouldBe listOf("deny")
                command.tabComplete(player, "дуэль", arrayOf("admin", "de")) shouldBe emptyList()
                player.performCommand("duel DEBUG") shouldBe true
                player.performCommand("duel admin Debug player") shouldBe true
                player.performCommand("duel admin help") shouldBe true
                val output = player.drainPlainMessages()
                output.isNotEmpty() shouldBe true
                output.none { it.contains("debug", true) } shouldBe true
                player.performCommand("duel admin qa server") shouldBe true
                player.drainPlainMessages().single().startsWith("ARCDUELS_QA kind=server") shouldBe op
            }
            val dialogs = DuelDialogFixture(plugin)
            player.performCommand("duel admin") shouldBe true
            dialogs.screen.id shouldBe "duels.admin"
            dialogs.screen.body.single().text.caption().contains("Арена") shouldBe true
        }
    }

    "restart-only server id never leaks into active admin status debug or GUI" {
        withReloadCommandPlugin { paper, plugin ->
            val admin = paper.addReadyDuelsPlayer(plugin, "StartupIdAdmin")
            admin.isOp = true
            admin.setLocale(java.util.Locale.forLanguageTag("ru-RU"))
            editCommandConfig(plugin) {
                set("server-id", "duels-next")
                set("server-display-names.duels-1", "<green>Startup node</green>")
                set("server-display-names.duels-next", "<red>Candidate node</red>")
            }

            plugin.reloadConfiguration().getOrThrow().restartRequired shouldBe
                setOf(ArcDuelsRestartOnlyField.SERVER_ID)
            plugin.config.getString("server-id") shouldBe "duels-next"

            admin.performCommand("duel admin status") shouldBe true
            val status = admin.drainPlainMessages().single()
            status.contains("Startup node") shouldBe true
            status.contains("Candidate node") shouldBe false

            val console = paper.server.consoleSender
            while (console.nextComponentMessage() != null) Unit
            paper.server.dispatchCommand(console, "duel admin debug server") shouldBe true
            val debug = PlainTextComponentSerializer.plainText().serialize(requireNotNull(console.nextComponentMessage()))
            debug.contains("server=duels-1") shouldBe true
            debug.contains("duels-next") shouldBe false

            val dialogs = DuelDialogFixture(plugin)
            admin.performCommand("duel admin") shouldBe true
            val card = dialogs.screen.body.single().text.caption()
            card.contains("Startup node") shouldBe true
            card.contains("Candidate node") shouldBe false
        }
    }

    "malformed YAML feedback never echoes a nearby secret to chat or diagnostics" {
        withReloadCommandPlugin { paper, plugin ->
            val admin = paper.addReadyDuelsPlayer(plugin, "SecretReloadAdm")
            admin.isOp = true
            admin.setLocale(java.util.Locale.ENGLISH)
            val secret = "super-secret-never-echo"
            File(plugin.dataFolder, "config.yml").writeText(
                "mysql:\n  password: '$secret'\n  broken: [unterminated\n",
            )

            admin.performCommand("duel admin reload") shouldBe true
            paper.awaitDuelsAdminIdle(plugin)

            val feedback = admin.drainPlainMessages().single()
            feedback.contains("invalid YAML configuration") shouldBe true
            feedback.contains(secret) shouldBe false
            configReloadFailureSummary(
                IllegalArgumentException("password=$secret"),
            ).contains(secret) shouldBe false
        }
    }
})

private fun withReloadCommandPlugin(block: (MockBukkitTestRuntime, ArcDuelsPlugin) -> Unit) {
    MockBukkitTestRuntime.open().use { paper ->
        failOnUnsupportedMockBukkitOperation {
            block(paper, paper.loadReadyDuelsPlugin())
        }
    }
}

private fun editCommandConfig(
    plugin: ArcDuelsPlugin,
    edit: YamlConfiguration.() -> Unit,
) {
    val file = File(plugin.dataFolder, "config.yml")
    val configuration = YamlConfiguration.loadConfiguration(file)
    configuration.edit()
    configuration.save(file)
}

private fun PlayerMock.drainPlainMessages(): List<String> {
    val plain = PlainTextComponentSerializer.plainText()
    val messages = mutableListOf<String>()
    while (true) {
        val message: Component = nextComponentMessage() ?: break
        messages += plain.serialize(message)
    }
    return messages
}
