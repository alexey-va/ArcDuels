package ru.ruscrafting.duels.paper

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.JoinConfiguration
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.plugin.java.JavaPlugin
import ru.arc.paper.menu.DialogTables
import ru.arc.paper.menu.PaperDialogBody
import ru.arc.paper.menu.PaperDialogRuntime
import ru.ruscrafting.duels.domain.ArenaSelection
import ru.ruscrafting.duels.domain.DuelPresetRepository
import ru.ruscrafting.duels.domain.DuelObjectiveType
import ru.ruscrafting.duels.domain.DuelRules
import ru.ruscrafting.duels.domain.PlayerId
import ru.ruscrafting.duels.domain.RecordedMatch
import ru.ruscrafting.duels.domain.ServerId
import ru.ruscrafting.duels.domain.StatisticsRepository
import ru.ruscrafting.duels.redis.ArenaChoice
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.CompletableFuture

class DuelGuiService internal constructor(
    private val plugin: JavaPlugin,
    private val kits: KitRegistry,
    private val statistics: StatisticsRepository,
    private val presets: DuelPresetRepository,
    private val sessions: DuelSessionManager,
    private val locales: LocaleService,
    admin: DuelAdminCommand,
    private val targets: DuelTargetDirectory,
    private val challengeAction: (Player, DuelTarget, DuelRules, ArenaSelection?) -> Component?,
    private val serverNames: ServerDisplayNames = ServerDisplayNames.load(plugin.config, plugin.logger::warning),
    private val arenaChoices: (DuelRules) -> List<ArenaChoice> = { emptyList() },
    private val multiplayerAction: (Player) -> Unit = {},
    private val dialogs: PaperDialogRuntime = PaperDialogRuntime(plugin),
    private val runtimeSettings: () -> ArcDuelsRuntimeSettings? = { null },
    startupServerId: ServerId = ServerId(plugin.config.getString("server-id", plugin.server.name)!!),
    private val wagersAvailable: () -> Boolean = { true },
) : Listener, AutoCloseable {
    private val requests = DuelDialogRequests(plugin, dialogs)
    private val management = DuelAdminDialogs(plugin, sessions, locales, admin, serverNames, startupServerId, dialogs)
    private val choosingLoadout = mutableSetOf<UUID>()

    /** A visit to the loadout catalog pins it for its entire subtree, including forms and pending reads. */
    internal fun activeConfigurationFlowCount(): Int = choosingLoadout.size

    private fun begin(player: Player) {
        requests.invalidate(player)
        dialogs.beginFlow(player)
    }

    fun openAdmin(player: Player) {
        begin(player)
        management.open(player)
    }

    private fun view(player: Player) = DuelDialogView(player, locales, dialogs)

    fun openChallenge(player: Player, target: DuelTarget) {
        begin(player)
        openObjectives(player, target)
    }

    fun openMain(player: Player) {
        begin(player)
        showMain(player)
    }

    private fun showMain(player: Player) {
        with(view(player)) {
            val guide = panel(
                text("main.queue", LocaleService.text("active", sessions.activeArenaCount()),
                    LocaleService.text("waiting", sessions.queueSize())),
            )
            val actions = buildList {
                add(action("challenge", 0xE18B, tip = text("tips.challenge")) { openTargets(player) })
                add(action("multiplayer", 0x10A012, tip = text("tips.multiplayer")) {
                    multiplayerAction(player)
                })
                add(action("modes", 0x10A014, tip = text("tips.modes")) { openModes(player) })
                add(action("kits", 0x10A01E, tip = text("tips.kits")) {
                    openKits(player)
                })
                add(action("stats", 0x10A000, tip = text("tips.stats")) { openStatistics(player) })
                add(action("leaderboard", 0x10A001, tip = text("tips.leaderboard")) { showLeaderboard(player, 0) })
                add(action("help", 0x10A01C) { showHelp(player) })
                if (sessions.hasPendingRecovery(player)) {
                    add(action("recovery", 0x10A01F, tip = text("tips.recovery")) {
                        if (sessions.hasPendingRecovery(player) && sessions.requestRecovery(player)) {
                            dialogs.close(player)
                            player.sendMessage(locales.notice(player, "session.recovery-requested"))
                        } else showMain(player)
                    })
                }
                if (player.canManageDuels()) {
                    add(action("admin", 0xF9069, tip = text("tips.admin")) {
                        if (player.canManageDuels()) management.open(player)
                        else showMain(player)
                    })
                }
            }
            show("main", body = listOf(guide), buttons = actions, reopen = { showMain(player) })
        }
    }

    private fun available(player: Player, target: DuelTarget): Boolean {
        if (target.uniqueId == player.uniqueId) return false
        val local = plugin.server.getPlayer(target.uniqueId) ?: return true
        return !sessions.isEngaged(local) && !sessions.isStateLocked(local)
    }

    private fun openTargets(player: Player, requestedPage: Int = 0, changed: Boolean = false) {
        val page = pageWindow(targets.players().filter { available(player, it) }, requestedPage, TARGETS_PER_PAGE)
        with(view(player)) {
            val body = buildList {
                if (changed) add(PaperDialogBody(text("targets.changed"), 296))
                if (page.items.isEmpty()) add(PaperDialogBody(text("targets.empty"), 296))
            }
            val actions = buildList {
                page.items.forEachIndexed { index, target ->
                    add(action("target_$index", 0x10A000, Component.text(target.name),
                        text("targets.server", LocaleService.component("server", serverNames.display(target.server)))) {
                        val current = targets.find(target.uniqueId)
                        if (current != null && available(player, current)) openObjectives(player, current)
                        else openTargets(player, page.index, changed = true)
                    })
                }
                page(page) { openTargets(player, it) }
            }
            show("targets", title("targets", page), body, actions, reopen = { openTargets(player, page.index) })
        }
    }

    private fun openObjectives(player: Player, target: DuelTarget) {
        with(view(player)) {
            val actions = DuelObjectiveType.entries.map { objective ->
                action(objective.key, objective.icon, text("modes.${objective.key}.label"), text("modes.${objective.key}.tip")) {
                    val current = targets.find(target.uniqueId)
                    if (current == null || !available(player, current)) {
                        show("objectives", body = listOf(PaperDialogBody(text("targets.changed"), 296)))
                    } else openLoadouts(player, current, objective)
                }
            }
            show("objectives", body = listOf(PaperDialogBody(
                text("targets.opponent", LocaleService.text("player", target.name)), 296,
            )), buttons = actions, reopen = { openObjectives(player, target) })
        }
    }

    private fun openModes(player: Player) {
        with(view(player)) {
            val rows = DuelObjectiveType.entries.map { objective ->
                listOf(text("modes.${objective.key}.name"), text("modes.${objective.key}.tip"))
            }
            show("modes", body = listOf(DialogTables.filledBody(rows, null, 296, listOf(27, 73), DialogTables.PanelSkin.NAVY)),
                buttons = listOf(action("challenge", 0xE18B, width = 200) { openTargets(player) }), columns = 1)
        }
    }

    private fun showHelp(player: Player) {
        with(view(player)) {
            val inventory = if (runtimeSettings()?.playerStateMode == PlayerStateMode.DISPOSABLE) "kits" else "protected"
            show("help", body = listOf(panel(text("help.invite"), text("help.respond"), text("help.$inventory"),
                text("help.leave"), text("help.stats"))),
                buttons = listOf(action("challenge", 0xE18B, width = 200) { openTargets(player) }), columns = 1)
        }
    }

    private fun openKits(player: Player, requestedPage: Int = 0) {
        val page = pageWindow(kits.all(), requestedPage, KITS_PER_PAGE)
        with(view(player)) {
            val actions = buildList {
                page.items.forEachIndexed { index, kit ->
                    add(action("kit_$index", kitIcon(kit), kitLabel(kit), kitTip(kit)) {
                        val current = kits.all().firstOrNull { it.id == kit.id }
                        if (current == null) openKits(player, page.index) else showKit(player, current)
                    })
                }
                page(page) { openKits(player, it) }
            }
            show("kits", title("kits", page), buttons = actions, reopen = { openKits(player, page.index) })
        }
    }

    private fun showKit(player: Player, kit: DuelKit) {
        with(view(player)) {
            show("kit", kitLabel(kit), body = kitBody(kit))
        }
    }

    private fun openLoadouts(player: Player, target: DuelTarget, objective: DuelObjectiveType) {
        val id = player.uniqueId
        choosingLoadout += id
        DuelSetupDialogs(
            player, target, kits, presets, view(player), requests, serverNames, arenaChoices, wagersAvailable,
            allowOwn = { runtimeSettings()?.ownInventoryEnabled ?: true },
            opponent = { targets.find(target.uniqueId)?.takeIf { available(player, it) } },
            onDismiss = { choosingLoadout.remove(id) },
            send = { current, rules, arena ->
                challengeAction(player, current, rules, arena).also { rejection ->
                    if (rejection == null) dialogs.close(player)
                }
            },
        ).loadouts(objective)
    }

    private fun <T> loadResults(
        player: Player,
        id: String,
        read: () -> CompletableFuture<T>,
        render: DuelDialogView.(T) -> Unit,
    ) {
        val ui = view(player)
        requests.load(player, ui, id, read, retry = { loadResults(player, id, read, render) }) { ui.render(it) }
    }

    private fun openStatistics(player: Player) {
        loadResults(player, "stats", { statistics.find(PlayerId(player.uniqueId)) }) { stats ->
            fun value(value: Any) = text("results.value", LocaleService.text("value", value))
            val card = facts(
                text("results.rating") to value(stats.rating),
                text("results.wins") to value(stats.wins),
                text("results.losses") to value(stats.losses),
                text("results.rate") to value("%.1f%%".format(java.util.Locale.ROOT, stats.winRate * 100)),
                text("results.streak") to value(stats.currentWinStreak),
                text("results.best") to value(stats.bestWinStreak),
            )
            show("stats", body = listOf(card),
                buttons = listOf(action("history", 0x10A018, width = 200) { showHistory(player, 0) }),
                columns = 1, reopen = { openStatistics(player) })
        }
    }

    fun openLeaderboard(player: Player, requestedPage: Int = 0) {
        begin(player)
        showLeaderboard(player, requestedPage)
    }

    private fun showLeaderboard(player: Player, requestedPage: Int) {
        loadResults(player, "leaderboard", {
            statistics.leaderboard(runtimeSettings()?.guiLeaderboardLimit ?: MAX_LEADERBOARD_ENTRIES).thenCompose { entries ->
                targets.names(entries.filter { it.playerName == null }.map { it.playerId.value }).thenApply { entries to it }
            }
        }) { (entries, names) ->
            val page = pageWindow(entries, requestedPage, LEADERS_PER_PAGE)
            val rows = page.items.map { entry ->
                val name = entry.playerName ?: names[entry.playerId.value] ?: entry.playerId.toString().take(8)
                listOf(
                    text("results.position", LocaleService.text("position", entry.position), LocaleService.text("player", name)),
                    Component.text(entry.rating),
                    text("results.record", LocaleService.text("wins", entry.wins), LocaleService.text("losses", entry.losses)),
                )
            }
            val body = if (rows.isEmpty()) listOf(PaperDialogBody(text("results.empty"), 296)) else listOf(
                PaperDialogBody(text("results.legend"), 296),
                DialogTables.filledBody(rows, listOf("player", "rating", "fights").map { text("results.$it") },
                    300, listOf(54, 23, 23), DialogTables.PanelSkin.NAVY),
            )
            show("leaderboard", title("leaderboard", page), body,
                buildList { page(page) { showLeaderboard(player, it) } },
                reopen = { showLeaderboard(player, page.index) })
        }
    }

    fun openHistory(player: Player, requestedPage: Int = 0) {
        begin(player)
        showHistory(player, requestedPage)
    }

    private fun showHistory(player: Player, requestedPage: Int) {
        val playerId = PlayerId(player.uniqueId)
        loadResults(player, "history", {
            statistics.recentMatches(playerId, runtimeSettings()?.guiHistoryLimit ?: MAX_HISTORY_ENTRIES)
        }) { matches ->
            val page = pageWindow(matches, requestedPage, MATCHES_PER_PAGE)
            val body = if (page.hasPrevious) emptyList() else
                listOf(PaperDialogBody(text(if (matches.isEmpty()) "results.empty" else "results.history"), 296))
            val actions = buildList {
                page.items.forEachIndexed { index, match ->
                    val (own, other) = match.scoreFor(playerId)
                    val won = match.wonBy(playerId)
                    val label = text(if (won) "results.win" else "results.loss",
                        LocaleService.text("player", opponentName(playerId, match)), LocaleService.text("score", "$own:$other"))
                    add(action("match_$index", 0xE50B, label, historyTip(player, playerId, match), width = 288) {
                        openHeadToHead(player, match)
                    })
                }
                if (page.hasPrevious) add(action("previous", 0xF9063, width = 288) { showHistory(player, page.index - 1) })
                if (page.hasNext) add(action("next", 0xF9064, width = 288) { showHistory(player, page.index + 1) })
            }
            show("history", title("history", page), body, actions, columns = 1,
                reopen = { showHistory(player, page.index) })
        }
    }

    private fun opponentName(playerId: PlayerId, match: RecordedMatch): String {
        val opponent = match.opponentOf(playerId)
        return match.opponentNameOf(playerId) ?: targets.find(opponent.value)?.name ?: opponent.toString().take(8)
    }

    private fun openHeadToHead(player: Player, recorded: RecordedMatch) {
        val playerId = PlayerId(player.uniqueId)
        val opponentId = recorded.opponentOf(playerId)
        loadResults(player, "opponent", { statistics.headToHead(playerId, opponentId) }) { comparison ->
            val name = opponentName(playerId, recorded)
            val target = targets.find(opponentId.value)?.takeIf { available(player, it) }
            val body = buildList {
                add(facts(
                    text("results.matches") to Component.text(comparison.matches),
                    text("results.you") to Component.text(comparison.winsFor(playerId)),
                    Component.text(name) to Component.text(comparison.winsFor(opponentId)),
                ))
                if (target == null) add(PaperDialogBody(text("targets.changed"), 296))
            }
            val actions = if (target == null) emptyList() else listOf(action("challenge", 0xE18B, width = 200) {
                val current = targets.find(opponentId.value)
                if (current != null && available(player, current)) openObjectives(player, current)
                else openHeadToHead(player, recorded)
            })
            show("opponent", body = body, buttons = actions, columns = 1, reopen = { openHeadToHead(player, recorded) })
        }
    }

    private fun historyTip(
        player: Player,
        playerId: PlayerId,
        match: RecordedMatch,
    ): Component {
        val (ownScore, opponentScore) = match.scoreFor(playerId)
        val rules = match.outcome.rules
        val arena =
            match.outcome.arenaId?.let { arenaId ->
                val selection = ArenaSelection(match.outcome.serverId, arenaId)
                arenaChoices(rules).firstOrNull { it.selection == selection }?.displayName ?: arenaId.value
            } ?: PlainTextComponentSerializer.plainText().serialize(locales.component(player, "menu.history.legacy-arena"))
        return Component.join(JoinConfiguration.newlines(),
            locales.lines(
                player,
                "dialog.results.detail",
                LocaleService.text("score", "$ownScore:$opponentScore"),
                LocaleService.component("objective", objectiveName(player, rules.objective)),
                LocaleService.component("loadout", loadoutName(player, rules)),
                LocaleService.text("bestof", rules.bestOf),
                LocaleService.component("ranked", locales.component(player, if (rules.ranked) "controller.ranked" else "controller.unranked")),
                LocaleService.component("server", serverNames.display(match.outcome.serverId)),
                LocaleService.text("arena", arena),
                LocaleService.text("time", HISTORY_TIME_FORMAT.format(match.outcome.completedAt.atZone(ZoneId.systemDefault()))),
                LocaleService.component("reason", locales.component(player, "menu.history.reason.${match.outcome.endReason.name.lowercase()}")),
                LocaleService.text("rating", match.ratingAfter(playerId)),
            ).toMutableList().apply {
                add(minOf(3, size), locales.component(player, "wager.summary", LocaleService.component("stake", wagerAmountComponent(rules.stakeMinor))))
            },
        )
    }

    private fun objectiveName(player: Player, objective: DuelObjectiveType): Component =
        locales.component(player, "objective.${objective.key}.name")

    private fun loadoutName(player: Player, rules: DuelRules): Component =
        rules.kitId?.let { kitId ->
            val key = "kit.${kitId.value}.name"
            val name = if (locales.hasKey(locales.language(player), key)) locales.component(player, key) else Component.text(kitId.value)
            locales.component(player, "controller.loadout-kit", LocaleService.component("kit", name))
        } ?: locales.component(player, "controller.loadout-own")

    @EventHandler
    fun onQuit(event: PlayerQuitEvent) {
        choosingLoadout.remove(event.player.uniqueId)
        requests.invalidate(event.player)
    }

    override fun close() {
        requests.close()
        choosingLoadout.clear()
        dialogs.close()
    }

    private companion object {
        const val TARGETS_PER_PAGE = 12
        const val LEADERS_PER_PAGE = 8
        const val MATCHES_PER_PAGE = 5
        const val MAX_LEADERBOARD_ENTRIES = 100
        const val MAX_HISTORY_ENTRIES = 100
        val HISTORY_TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm")
    }
}

internal const val KITS_PER_PAGE = 10

internal val DuelObjectiveType.key: String get() = name.lowercase().replace("king_of_the_hill", "koth")

internal val DuelObjectiveType.icon: Int
    get() = when (this) {
        DuelObjectiveType.ELIMINATION -> 0xE18B
        DuelObjectiveType.KING_OF_THE_HILL -> 0x10A001
        DuelObjectiveType.SUMO -> 0xE5C5
        DuelObjectiveType.BOXING -> 0xE5B3
        DuelObjectiveType.COMBO -> 0xE5C1
    }

internal data class PageWindow<T>(val index: Int, val totalPages: Int, val items: List<T>) {
    val hasPrevious: Boolean get() = index > 0
    val hasNext: Boolean get() = index + 1 < totalPages
}

internal fun <T> pageWindow(items: List<T>, requestedPage: Int, pageSize: Int): PageWindow<T> {
    require(pageSize > 0) { "Page size must be positive" }
    val totalPages = maxOf(1, (items.size + pageSize - 1) / pageSize)
    val index = requestedPage.coerceIn(0, totalPages - 1)
    val fromIndex = index * pageSize
    return PageWindow(index, totalPages, items.subList(fromIndex, minOf(items.size, fromIndex + pageSize)))
}
