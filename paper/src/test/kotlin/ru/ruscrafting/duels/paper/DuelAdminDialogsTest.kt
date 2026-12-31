package ru.ruscrafting.duels.paper

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.Location
import org.bukkit.configuration.file.YamlConfiguration
import ru.arc.paper.menu.PaperDialogRuntime
import ru.arc.paper.menu.PaperDialogScreen
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.persistence.AtomicFileStore
import ru.ruscrafting.duels.domain.ServerId
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@Suppress("DEPRECATION")
class DuelAdminDialogsTest : StringSpec({
    "administrator sees current status and the native editor in both languages" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadReadyDuelsPlugin()
            val player = paper.addReadyDuelsPlayer(plugin, "DuelAdmin").apply { isOp = true }
            val dialogs = DuelDialogFixture(plugin)
            val screens = linkedMapOf<String, PaperDialogScreen>()
            val longId = "w".repeat(48)
            for (suffix in listOf("", "_en")) {
                if (suffix.isNotEmpty()) {
                    plugin.config.set("locale.default", "en")
                    plugin.saveConfig()
                    plugin.reloadConfiguration().getOrThrow()
                }
                player.performCommand("duel admin") shouldBe true
                dialogs.screen.id shouldBe "duels.admin"
                dialogs.screen.exitButton!!.closeDialogBeforeAction shouldBe true
                dialogs.screen.body.single().text.caption().contains("0 / 1") shouldBe true
                screens["admin$suffix"] = dialogs.screen
                dialogs.click(player, "create")
                dialogs.screen.inputs.single().maxLength shouldBe 48
                screens["create$suffix"] = dialogs.screen
                for (raw in listOf("", "bad.id", "EXAMPLE", longId + "a")) {
                    dialogs.click(player, "submit", mapOf("arena" to raw))
                    dialogs.screen.inputs.single().initial shouldBe raw.take(48)
                    dialogs.registered("submit") shouldBe true
                    if (raw == "bad.id") screens["invalid$suffix"] = dialogs.screen
                }
                plugin.config.contains("arenas.$longId") shouldBe false
                dialogs.click(player, "exit")
                dialogs.screen.id shouldBe "duels.admin"
                dialogs.click(player, "arenas")
                dialogs.registered("fill_end") shouldBe false
                screens["arenas$suffix"] = dialogs.screen
                dialogs.click(player, "arena_0")
                dialogs.screen.id shouldBe "duels.admin_arena"
                dialogs.registered("enable") shouldBe true
                screens["arena$suffix"] = dialogs.screen
                dialogs.click(player, "objectives")
                dialogs.screen.id shouldBe "duels.admin_objectives"
                screens["objectives$suffix"] = dialogs.screen
                dialogs.click(player, "exit")
                dialogs.click(player, "exit")
                dialogs.click(player, "exit")
                dialogs.click(player, "recovery")
                dialogs.label("player_0") shouldBe player.name
                screens["recovery$suffix"] = dialogs.screen
            }
            repeat(9) { plugin.config.set("arenas.room$it.enabled", false) }
            plugin.config.set("arenas.$longId.enabled", true)
            player.performCommand("duel") shouldBe true
            dialogs.click(player, "admin")
            dialogs.click(player, "arenas")
            screens["first_page"] = dialogs.screen
            dialogs.click(player, "next")
            screens["last_page"] = dialogs.screen
            dialogs.screen.buttons.first().tooltip.caption().contains(longId) shouldBe true
            dialogs.click(player, "arena_0")
            dialogs.registered("disable") shouldBe true
            screens["long_id"] = dialogs.screen
            dialogs.click(player, "exit")
            dialogs.screen.id shouldBe "duels.admin_arenas"
            dialogs.registered("previous") shouldBe true
            plugin.config.set("arenas.$longId", null)
            dialogs.click(player, "arena_0")
            dialogs.screen.id shouldBe "duels.admin_arenas"
            dialogs.registered("previous") shouldBe false
            dialogs.click(player, "exit")
            dialogs.screen.id shouldBe "duels.admin"
            dialogs.click(player, "exit")
            dialogs.screen.id shouldBe "duels.main"
            screens.values.forEach(::assertArtwork)
            exportScreens(screens, "duel-admin")
        }
    }

    "successful creation retires the form and an invalid arena stays disabled after rollback" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadReadyDuelsPlugin()
            val player = paper.addReadyDuelsPlayer(plugin, "FormAdmin").apply { isOp = true }
            val dialogs = DuelDialogFixture(plugin)
            player.performCommand("duel") shouldBe true
            dialogs.click(player, "admin")
            repeat(3) { index ->
                dialogs.click(player, "create")
                val stale = dialogs.key("submit")
                dialogs.click(player, "submit", mapOf("arena" to " Winter_$index "))
                dialogs.screen.buttons.isEmpty() shouldBe true
                paper.awaitDuelsAdminIdle(plugin)
                dialogs.screen.inputs.isEmpty() shouldBe true
                dialogs.screen.body.single().text.caption().contains("winter_$index") shouldBe true
                dialogs.dispatch(player, stale, mapOf("arena" to "duplicate"))
                plugin.config.contains("arenas.duplicate") shouldBe false
                if (index == 0) {
                    dialogs.click(player, "enable")
                    dialogs.registered("disable") shouldBe false
                    paper.awaitDuelsAdminIdle(plugin)
                    plugin.config.getBoolean("arenas.winter_0.enabled") shouldBe false
                    val stored = YamlConfiguration.loadConfiguration(plugin.dataFolder.resolve("config.yml"))
                    stored.get("arenas.winter_0.enabled") shouldBe false
                    dialogs.registered("enable") shouldBe true
                    dialogs.screen.body.single().text.caption().contains("Статус не изменился") shouldBe true
                }
                dialogs.click(player, "exit")
                dialogs.screen.id shouldBe "duels.admin"
            }
            dialogs.click(player, "exit")
            dialogs.screen.id shouldBe "duels.main"
        }
    }

    "failed arena writes keep the current form, original bounds and catalog" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadReadyDuelsPlugin()
            val player = paper.addReadyDuelsPlayer(plugin, "DiskAdmin").apply { isOp = true }
            val catalog = mockk<PaperArenaCatalog>(relaxed = true)
            val sessions = mockk<DuelSessionManager>(relaxed = true)
            val locales = LocaleService.load(plugin)
            val names = ServerDisplayNames.load(plugin.config, plugin.logger::warning)
            var write = CompletableFuture<DuelConfigWrite>()
            val command = DuelAdminCommand(plugin, catalog, sessions, locales, names, saveAsync = { write })
            PaperDialogRuntime(plugin).use { runtime ->
                val dialogs = DuelDialogFixture(runtime)
                val screens = linkedMapOf<String, PaperDialogScreen>()
                runtime.beginFlow(player)
                DuelAdminDialogs(plugin, sessions, locales, command, names, ServerId("local"), runtime).open(player)
                dialogs.click(player, "create")
                dialogs.click(player, "submit", mapOf("arena" to "Undrafted"))
                plugin.config.contains("arenas.undrafted") shouldBe false
                write.completeExceptionally(IOException("disk full"))
                plugin.config.contains("arenas.undrafted") shouldBe false
                dialogs.screen.inputs.single().initial shouldBe "Undrafted"
                dialogs.screen.body.single().text.caption().contains("Не удалось сохранить") shouldBe true
                screens["save_failed"] = dialogs.screen
                dialogs.click(player, "exit")
                plugin.config.set("arenas.example.bounds.min.x", 10.0)
                plugin.config.set("arenas.example.bounds.max.x", -4.0)
                dialogs.click(player, "arenas")
                dialogs.click(player, "arena_0")
                write = CompletableFuture.failedFuture(IOException("disk full"))
                dialogs.click(player, "enable")
                plugin.config.getBoolean("arenas.example.enabled") shouldBe false
                plugin.config.getDouble("arenas.example.bounds.min.x") shouldBe 10.0
                plugin.config.getDouble("arenas.example.bounds.max.x") shouldBe -4.0
                dialogs.registered("enable") shouldBe true
                dialogs.registered("disable") shouldBe false
                dialogs.screen.body.single().text.caption().contains("Не удалось сохранить") shouldBe true
                screens["enable_failed"] = dialogs.screen
                val oldLoadouts = plugin.config.get("arenas.example.allowed-loadouts")
                dialogs.click(player, "loadouts")
                plugin.config.get("arenas.example.allowed-loadouts") shouldBe oldLoadouts
                val oldWorld = plugin.config.get("arenas.example.first-spawn.world")
                dialogs.click(player, "spawn1")
                plugin.config.get("arenas.example.first-spawn.world") shouldBe oldWorld
                plugin.config.set("arenas.example.enabled", true)
                dialogs.click(player, "enable")
                dialogs.click(player, "disable")
                plugin.config.getBoolean("arenas.example.enabled") shouldBe true
                dialogs.registered("disable") shouldBe true
                verify(exactly = 0) { catalog.reload(plugin) }
                verify(exactly = 0) { catalog.disable(any()) }

                write = CompletableFuture()
                dialogs.click(player, "disable")
                dialogs.click(player, "exit")
                val count = dialogs.shows
                write.completeExceptionally(IOException("disk full"))
                dialogs.shows shouldBe count
                dialogs.current(player)?.id shouldBe "duels.admin_arenas"

                write = CompletableFuture.completedFuture(DuelConfigWrite.UNCONFIRMED)
                dialogs.click(player, "arena_0")
                dialogs.click(player, "disable")
                plugin.config.getBoolean("arenas.example.enabled") shouldBe true
                dialogs.screen.buttons.isEmpty() shouldBe true
                dialogs.screen.body.single().text.caption().contains("обнови настройки") shouldBe true
                screens["unconfirmed"] = dialogs.screen
                exportScreens(screens, "duel-admin-errors")
            }
        }
    }

    "failed rollback leaves the old arena active and bars another save until a successful reload" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadReadyDuelsPlugin()
            val player = paper.addReadyDuelsPlayer(plugin, "RetryAdmin").apply { isOp = true }
            val sessions = mockk<DuelSessionManager>(relaxed = true)
            val locales = LocaleService.load(plugin)
            val names = ServerDisplayNames.load(plugin.config, plugin.logger::warning)
            val writes = mutableListOf<Any?>()
            var reloads = 0
            val command = DuelAdminCommand(plugin, mockk(relaxed = true), sessions, locales, names,
                saveAsync = { snapshot ->
                    writes.add(snapshot["arenas.example.enabled"])
                    if (writes.size == 2) CompletableFuture.failedFuture(IOException("disk full"))
                    else CompletableFuture.completedFuture(DuelConfigWrite.SAVED)
                },
                reloadAction = {
                    if (++reloads <= 2) CompletableFuture.failedFuture(IllegalArgumentException("Invalid arena"))
                    else CompletableFuture.completedFuture(ArcDuelsReloadReport(2, 0, false, emptySet()))
                })
            PaperDialogRuntime(plugin).use { runtime ->
                val dialogs = DuelDialogFixture(runtime)
                runtime.beginFlow(player)
                DuelAdminDialogs(plugin, sessions, locales, command, names, ServerId("local"), runtime).open(player)
                dialogs.click(player, "arenas")
                dialogs.click(player, "arena_0")
                dialogs.click(player, "enable")
                writes shouldBe listOf(true, false)
                plugin.config.getBoolean("arenas.example.enabled") shouldBe false
                dialogs.screen.buttons.isEmpty() shouldBe true
                dialogs.screen.body.single().text.caption().contains("обнови настройки") shouldBe true
                val console = paper.server.consoleSender
                val disable = listOf("arena", "disable", "example")
                command.execute(console, disable)
                command.execute(console, listOf("reload"))
                command.execute(console, disable)
                writes shouldBe listOf(true, false)
                command.execute(console, listOf("arena", "reload"))
                command.execute(console, disable)
                writes shouldBe listOf(true, false, false)
                reloads shouldBe 3
            }
        }
    }

    "atomic write errors are reconciled against the file once without repeating the mutation" {
        fun afterError(actual: String): DuelConfigWrite {
            val store = mockk<AtomicFileStore<String>>()
            every { store.loadOrNull() } returnsMany listOf("before", actual)
            every { store.write("candidate") } throws IOException("directory sync failed")
            return try {
                writeDuelConfiguration(store, "candidate")
            } finally {
                verify(exactly = 1) { store.write("candidate") }
                verify(exactly = 2) { store.loadOrNull() }
            }
        }
        shouldThrow<IOException> { afterError("before") }
        afterError("candidate") shouldBe DuelConfigWrite.RECHECKED
        afterError("different") shouldBe DuelConfigWrite.UNCONFIRMED
        val unreadable = mockk<AtomicFileStore<String>>()
        every { unreadable.loadOrNull() } returns "before" andThenThrows IOException("read failed")
        every { unreadable.write("candidate") } throws IOException("unknown commit")
        writeDuelConfiguration(unreadable, "candidate") shouldBe DuelConfigWrite.UNCONFIRMED
    }

    "editor saves each point and loadout, keeps the final mode and rechecks concurrent changes" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadReadyDuelsPlugin()
            val player = paper.addReadyDuelsPlayer(plugin, "PointAdmin").apply { isOp = true }
            val dialogs = DuelDialogFixture(plugin)
            player.performCommand("duel admin") shouldBe true
            dialogs.click(player, "arenas")
            dialogs.click(player, "arena_0")
            plugin.config.set("arenas.example.enabled", true)
            dialogs.click(player, "enable")
            dialogs.registered("disable") shouldBe true
            plugin.config.getBoolean("arenas.example.enabled") shouldBe true
            dialogs.click(player, "disable")
            paper.awaitDuelsAdminIdle(plugin)
            plugin.config.getBoolean("arenas.example.enabled") shouldBe false

            val points = listOf("spawn1" to "first-spawn", "spawn2" to "second-spawn",
                "corner1" to "bounds.min", "corner2" to "bounds.max", "lobby" to "lobby", "hill" to "hill.center")
            for ((index, point) in points.withIndex()) {
                val x = index + 10.5
                player.teleport(Location(player.world, x, 75.0, -6.5))
                dialogs.click(player, point.first)
                paper.awaitDuelsAdminIdle(plugin)
                plugin.config.getDouble("arenas.example.${point.second}.x") shouldBe x
                dialogs.screen.buttons.single { it.id.value == point.first }.tooltip.caption().contains(x.toString()) shouldBe true
            }
            for (gear in listOf(ArenaLoadoutSelection.OWN_INVENTORY, ArenaLoadoutSelection.KIT, ArenaLoadoutSelection.ALL)) {
                dialogs.click(player, "loadouts")
                paper.awaitDuelsAdminIdle(plugin)
                ArenaLoadoutSelection.from(requireNotNull(plugin.config.getConfigurationSection("arenas.example"))) shouldBe gear
            }
            dialogs.click(player, "objectives")
            for (id in listOf("boxing", "sumo", "combo", "koth")) {
                dialogs.click(player, id)
                paper.awaitDuelsAdminIdle(plugin)
                dialogs.label(id).startsWith("○ ") shouldBe true
            }
            dialogs.click(player, "elimination")
            dialogs.screen.body.single().text.caption().contains("хотя бы один") shouldBe true
            plugin.config.getStringList("arenas.example.allowed-objectives") shouldBe listOf("ELIMINATION")
            dialogs.click(player, "boxing")
            paper.awaitDuelsAdminIdle(plugin)
            dialogs.label("boxing").startsWith("✔ ") shouldBe true
            plugin.config.set("arenas.example.allowed-objectives", listOf("invalid"))
            dialogs.click(player, "elimination")
            dialogs.screen.buttons.isEmpty() shouldBe true
            plugin.config.getStringList("arenas.example.allowed-objectives") shouldBe listOf("invalid")
            dialogs.click(player, "exit")
            dialogs.screen.id shouldBe "duels.admin_arena"
            dialogs.click(player, "exit")
            dialogs.screen.id shouldBe "duels.admin_arenas"
        }
    }

    "recovery tracks an online player by UUID and discards stale clicks when access changes" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadReadyDuelsPlugin()
            val player = paper.addReadyDuelsPlayer(plugin, "RestoreAdmin").apply { isOp = true }
            val target = paper.addReadyDuelsPlayer(plugin, "APlayer")
            val dialogs = DuelDialogFixture(plugin)
            player.performCommand("duel admin") shouldBe true
            dialogs.click(player, "recovery")
            dialogs.label("player_0") shouldBe target.name
            dialogs.click(player, "player_0")
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            var message = player.nextComponentMessage()
            while (message == null && System.nanoTime() < deadline) {
                paper.performTicks(1)
                Thread.sleep(1)
                message = player.nextComponentMessage()
            }
            requireNotNull(message).caption().contains("У APlayer нет доступного снимка") shouldBe true
            dialogs.current(player)?.id shouldBe "duels.admin_recovery"
            target.disconnect()
            dialogs.click(player, "player_0")
            dialogs.screen.body.single().text.caption().contains("вышел") shouldBe true
            dialogs.label("player_0") shouldBe player.name
            player.nextComponentMessage() shouldBe null
            player.isOp = false
            dialogs.click(player, "player_0")
            dialogs.current(player) shouldBe null
            requireNotNull(player.nextComponentMessage()).caption().contains("arcduels.admin") shouldBe true

            player.isOp = true
            player.performCommand("duel admin") shouldBe true
            dialogs.click(player, "create")
            player.isOp = false
            dialogs.click(player, "submit", mapOf("arena" to "revoked"))
            plugin.config.contains("arenas.revoked") shouldBe false
            dialogs.current(player) shouldBe null
        }
    }

    "a second administrator cannot steal a pending reload or bypass its save barrier" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadReadyDuelsPlugin()
            val first = paper.addReadyDuelsPlayer(plugin, "FirstAdmin").apply { isOp = true }
            val second = paper.addReadyDuelsPlayer(plugin, "SecondAdmin").apply { isOp = true }
            val dialogs = DuelDialogFixture(plugin)
            first.performCommand("duel admin") shouldBe true
            second.performCommand("duel admin") shouldBe true
            dialogs.click(second, "create")
            dialogs.click(first, "reload")
            dialogs.click(second, "submit", mapOf("arena" to "pending"))
            dialogs.current(first)!!.buttons.isEmpty() shouldBe true
            dialogs.current(second)!!.inputs.single().initial shouldBe "pending"
            paper.awaitDuelsAdminIdle(plugin)
            dialogs.current(first)!!.buttons.any { it.id.value == "reload" } shouldBe true
            dialogs.current(second)!!.inputs.single().initial shouldBe "pending"
            plugin.config.contains("arenas.pending") shouldBe false
            dialogs.click(first, "reload")
            first.isOp = false
            paper.awaitDuelsAdminIdle(plugin)
            dialogs.current(first) shouldBe null
            dialogs.current(second)!!.inputs.single().initial shouldBe "pending"
        }
    }
})
