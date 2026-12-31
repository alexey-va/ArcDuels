package ru.ruscrafting.duels.paper

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.JoinConfiguration
import org.bukkit.configuration.ConfigurationSection
import org.bukkit.entity.Player
import org.bukkit.plugin.java.JavaPlugin
import ru.arc.paper.menu.PaperDialogBody
import ru.arc.paper.menu.PaperDialogInputId
import ru.arc.paper.menu.PaperDialogRuntime
import ru.arc.paper.menu.PaperDialogTextInput
import ru.ruscrafting.duels.domain.ArenaId
import ru.ruscrafting.duels.domain.DuelObjectiveType
import ru.ruscrafting.duels.domain.ServerId
import java.util.Locale

/** The command and the main menu enter the same editor. The caller owns beginFlow. */
internal class DuelAdminDialogs(
    private val plugin: JavaPlugin,
    private val sessions: DuelSessionManager,
    private val locales: LocaleService,
    private val admin: DuelAdminCommand,
    private val serverNames: ServerDisplayNames,
    private val startupServerId: ServerId,
    private val dialogs: PaperDialogRuntime,
) {
    fun open(player: Player) = Editor(player).home()

    private inner class Editor(private val player: Player) {
        private val view = DuelDialogView(player, locales, dialogs) {
            player.canManageDuels().also { allowed ->
                if (!allowed) player.sendMessage(locales.notice(player, "admin.no-permission",
                    LocaleService.text("permission", DUEL_ADMIN_PERMISSION)))
            }
        }

        /** Re-authorize restored parents and late completions as well as native actions. */
        private inline fun screen(content: DuelDialogView.() -> Unit) {
            if (view.hasAccess()) view.content()
        }

        fun home(): Unit = screen {
            val ids = arenaIds()
            val enabled = ids.count { plugin.config.getBoolean("arenas.$it.enabled") }
            fun count(value: Int) = text("results.value", LocaleService.text("value", value))
            val status = facts(
                text("admin.server") to serverNames.display(startupServerId),
                text("admin.online-arenas") to text("admin.count", LocaleService.text("count", enabled),
                    LocaleService.text("total", ids.size)),
                text("admin.active") to count(sessions.activeArenaCount()),
                text("admin.waiting") to count(sessions.queueSize()),
                text("admin.pending") to count(sessions.pendingRecoveryCount()),
            )
            val actions = listOf(
                action("arenas", 0xE510, text("admin.arenas")) { arenas() },
                action("create", 0xF9062, text("admin.create")) { create() },
                action("recovery", 0x10A01F, text("admin.recovery"),
                    text("admin.recovery-tip", LocaleService.text("players", plugin.server.onlinePlayers.size))) { recovery() },
                action("reload", 0xF9072, text("admin.reload"), text("admin.reload-tip")) {
                    change("admin", listOf("reload")) { home() }
                },
            )
            show("admin", body = listOf(status), buttons = actions, reopen = ::home)
        }

        /**
         * A pending write keeps the current visit and only its history footer. Leaving it
         * invalidates this exact completion, even if a different duels screen is open later.
         */
        private fun change(id: String, args: List<String>, rejected: String = "not-applied", refresh: (String?) -> Unit) {
            var dismissed = false
            var finished = false
            admin.execute(player, args) { result ->
                finished = true
                if (dismissed || !dialogs.ownsCurrentVisit(player)) return@execute
                when (result) {
                    DuelAdminResult.APPLIED -> refresh(null)
                    DuelAdminResult.REJECTED -> refresh(rejected)
                    DuelAdminResult.SAVE_FAILED -> refresh("save-failed")
                    DuelAdminResult.RELOAD_REQUIRED -> screen { show(id, body = listOf(panel(text("admin.reload-required")))) }
                }
            }
            if (!finished) view.show(id, body = listOf(view.panel(view.text("admin.saving"))),
                onDismiss = { dismissed = true })
        }

        /** Creation and editing share one visit, so Back cannot resubmit a completed form. */
        private fun create(initial: String = "", error: String? = null): Unit = screen {
            val input = PaperDialogTextInput(ARENA_INPUT, text("admin.input"), initial.take(ID_LENGTH),
                width = 260, maxLength = ID_LENGTH)
            val help = text("admin.format")
            val body = if (error == null) panel(help) else panel(help, text("admin.$error"))
            val submit = action("submit", 0xF9065, text("admin.submit"), width = 200) {
                val raw = it.text(ARENA_INPUT).orEmpty()
                val id = try {
                    ArenaId(raw.trim().lowercase()).value
                } catch (_: IllegalArgumentException) {
                    return@action create(raw, "invalid")
                }
                if (arenaIds().any { existing -> existing.equals(id, ignoreCase = true) }) {
                    return@action create(raw, "exists")
                }
                change("admin_arena", listOf("arena", "create", id), rejected = "busy") { error ->
                    if (error == null) arena(id) else create(raw, error)
                }
            }
            show("admin_arena", text("titles.admin_create"), listOf(body), listOf(submit),
                columns = 1, inputs = listOf(input))
        }

        private fun arenas(requested: Int = 0, changed: Boolean = false): Unit = screen {
            val page = pageWindow(arenaIds(), requested, PAGE_SIZE)
            val body = when {
                page.items.isEmpty() -> listOf(panel(text("admin.empty")))
                changed -> listOf(PaperDialogBody(text("admin.missing"), 296))
                else -> emptyList()
            }
            val actions = buildList {
                page.items.forEachIndexed { index, id ->
                    val section = section(id) ?: return@forEachIndexed
                    val enabled = section.getBoolean("enabled")
                    // Bound the visible caption only. The tooltip and command retain the full ID.
                    val short = if (id.length <= 14) id else id.take(8) + "…" + id.takeLast(5)
                    val label = text(if (enabled) "admin.active-entry" else "admin.entry", LocaleService.text("arena", short))
                    val tip = Component.join(JoinConfiguration.newlines(), buildList {
                        add(Component.empty())
                        add(overview(id, enabled))
                        add(Component.empty())
                        for (point in Point.entries) add(marked(text("admin.${point.id}"), point.position(section) != null))
                        add(Component.empty())
                    })
                    add(action("arena_$index", 0xE510, label, tip) {
                        if (section(id) == null) arenas(page.index, changed = true) else arena(id)
                    })
                }
                page(page) { arenas(it) }
            }
            show("admin_arenas", title("admin_arenas", page), body, actions, reopen = { arenas(page.index) })
        }

        private fun arena(id: String, error: String? = null): Unit = screen {
            val current = section(id) ?: return@screen missingArena()
            val enabled = current.getBoolean("enabled")
            val gear = current.gear() ?: return@screen invalidRules("admin_arena")
            val note = error ?: if (enabled) "moves-disable" else "move"
            val info = panel(overview(id, enabled), text("admin.$note"))
            val actions = buildList {
                for (point in Point.entries) {
                    val position = point.position(current)
                    val label = marked(text("admin.${point.id}"), position != null)
                    val coordinates = position?.let { text("admin.position", LocaleService.text("value", it)) }
                        ?: text("admin.unset")
                    val tip = if (point == Point.HILL) text("admin.hill-tip", LocaleService.component("position", coordinates))
                        else coordinates
                    add(action(point.id, point.icon, label, tip) {
                        if (section(id) !== current || current.getBoolean("enabled") != enabled) return@action arena(id)
                        change("admin_arena", listOfNotNull("arena", point.operation, id, point.index)) { arena(id, it) }
                    })
                }
                val next = gear.next().commandValue
                add(action("loadouts", 0x10A01E, text("admin.gear-${gear.commandValue}"),
                    text("admin.change-gear", LocaleService.component("next", text("admin.gear-$next")))) {
                    if (section(id) !== current || current.gear() != gear) return@action arena(id)
                    change("admin_arena", listOf("arena", "setloadouts", id, next)) { arena(id, it) }
                })
                add(action("objectives", 0x10A014, text("admin.objectives")) { objectives(id) })
                val op = if (enabled) "disable" else "enable"
                add(action(op, if (enabled) 0xF9072 else 0xF9073, text("admin.$op"), text("admin.$op-tip")) {
                    if (section(id) !== current || current.getBoolean("enabled") != enabled) return@action arena(id)
                    change("admin_arena", listOf("arena", op, id)) { arena(id, it) }
                })
            }
            show("admin_arena", body = listOf(info), buttons = actions, reopen = { arena(id) })
        }

        private fun objectives(id: String, error: String? = null): Unit = screen {
            val current = section(id) ?: return@screen missingArena()
            val selected = current.modes() ?: return@screen invalidRules("admin_objectives")
            val name = overview(id, current.getBoolean("enabled"))
            val info = if (error == null) panel(name) else panel(name, text("admin.$error"))
            val choices = DuelObjectiveType.entries.map { objective ->
                val label = text("modes.${objective.key}.name").color(null)
                action(objective.key, objective.icon, marked(label, objective in selected), text("modes.${objective.key}.tip")) {
                    if (section(id) !== current || current.modes() != selected) {
                        return@action objectives(id)
                    }
                    val next = if (objective in selected) selected - objective else selected + objective
                    if (next.isEmpty()) return@action objectives(id, "required")
                    change("admin_objectives", listOf("arena", "setobjectives", id) + next.map { it.key }) {
                        objectives(id, it)
                    }
                }
            }
            show("admin_objectives", body = listOf(info), buttons = choices, reopen = { objectives(id) })
        }

        private fun recovery(requested: Int = 0, offline: Boolean = false): Unit = screen {
            val players = plugin.server.onlinePlayers.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
            val page = pageWindow(players, requested, PAGE_SIZE)
            val actions = buildList {
                page.items.forEachIndexed { index, target ->
                    val uuid = target.uniqueId
                    add(action("player_$index", 0x10A000, Component.text(target.name), text("admin.restore-tip")) {
                        val online = plugin.server.getPlayer(uuid)?.takeIf { it.isOnline }
                        if (online != null) admin.execute(player, listOf("recover", online.name))
                        recovery(page.index, offline = online == null)
                    })
                }
                page(page) { recovery(it) }
            }
            val body = if (offline) listOf(PaperDialogBody(text("admin.offline"), 296)) else emptyList()
            show("admin_recovery", title("admin_recovery", page), body, actions, reopen = { recovery(page.index) })
        }

        private fun marked(name: Component, selected: Boolean) =
            view.text(if (selected) "admin.selected" else "admin.unselected", LocaleService.component("name", name))

        private fun overview(id: String, enabled: Boolean) =
            view.text("admin.overview", LocaleService.text("arena", id),
                LocaleService.component("state", view.text(if (enabled) "admin.enabled" else "admin.disabled")))

        private fun missingArena() {
            dialogs.back(player)
        }

        private fun invalidRules(id: String) {
            view.show(id, body = listOf(view.panel(view.text("admin.invalid-rules"))))
        }

        // Disabled drafts are not parsed by the active catalog. An incomplete draft must not
        // break the click dispatcher or make other arenas inaccessible.
        private fun ConfigurationSection.gear() = try {
            ArenaLoadoutSelection.from(this)
        } catch (_: IllegalArgumentException) {
            null
        }

        private fun ConfigurationSection.modes() = try {
            readArenaAllowedObjectives(this)
        } catch (_: IllegalArgumentException) {
            null
        }

        private fun section(id: String) = plugin.config.getConfigurationSection("arenas.$id")

        private fun arenaIds() = plugin.config.getConfigurationSection("arenas")?.getKeys(false)?.sorted().orEmpty()
    }

    private enum class Point(val id: String, val path: String, val operation: String, val icon: Int, val index: String? = null) {
        FIRST("spawn1", "first-spawn", "setspawn", 0x10A012, "1"),
        SECOND("spawn2", "second-spawn", "setspawn", 0x10A012, "2"),
        MIN("corner1", "bounds.min", "setcorner", 0x1FA93, "1"),
        MAX("corner2", "bounds.max", "setcorner", 0x1FA93, "2"),
        LOBBY("lobby", "lobby", "setlobby", 0xE501),
        HILL("hill", "hill.center", "sethill", 0x10A001),
        ;

        fun position(arena: ConfigurationSection): String? {
            val point = arena.getConfigurationSection(path) ?: return null
            if (!point.contains("x") || !point.contains("y") || !point.contains("z")) return null
            val xyz = "%.1f, %.1f, %.1f".format(Locale.ROOT, point.getDouble("x"), point.getDouble("y"), point.getDouble("z"))
            if (this == MIN || this == MAX) return xyz
            val world = point.getString("world")?.takeIf(String::isNotBlank) ?: return null
            return "$world  $xyz"
        }
    }

    private companion object {
        const val PAGE_SIZE = 10
        const val ID_LENGTH = 48
        val ARENA_INPUT = PaperDialogInputId.of("arena")
    }
}
