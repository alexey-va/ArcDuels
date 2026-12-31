package ru.ruscrafting.duels.paper

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.event.HoverEvent
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.TextColor
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.plugin.java.JavaPlugin
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.whenCompleteSync
import ru.arc.paper.menu.DialogTables
import ru.arc.paper.menu.PaperDialogRuntime
import ru.arc.paper.network.BackendTransferResult
import ru.ruscrafting.duels.domain.DuelMode
import ru.ruscrafting.duels.domain.ArenaSelection
import ru.ruscrafting.duels.domain.DuelRules
import ru.ruscrafting.duels.domain.KitId
import ru.ruscrafting.duels.domain.MatchId
import ru.ruscrafting.duels.domain.MAX_MULTIPLAYER_PARTICIPANTS
import ru.ruscrafting.duels.domain.MIN_MULTIPLAYER_PARTICIPANTS
import ru.ruscrafting.duels.domain.MultiplayerKitPolicy
import ru.ruscrafting.duels.domain.MultiplayerLayout
import ru.ruscrafting.duels.domain.MultiplayerParticipant
import ru.ruscrafting.duels.domain.MultiplayerRoster
import ru.ruscrafting.duels.domain.MultiplayerRules
import ru.ruscrafting.duels.domain.defaultMultiplayerModifiers
import ru.ruscrafting.duels.domain.DuelObjectiveType
import ru.ruscrafting.duels.domain.PlayerId
import ru.ruscrafting.duels.domain.ServerId
import ru.ruscrafting.duels.redis.CrossServerGroupBus
import ru.ruscrafting.duels.redis.CrossServerGroupMessage
import ru.ruscrafting.duels.redis.GroupLobbyMessageType
import ru.ruscrafting.duels.redis.GroupLobbyResponse
import ru.ruscrafting.duels.redis.NetworkArenaDirectory
import ru.ruscrafting.duels.redis.NetworkGroupParticipant
import java.time.Clock
import java.util.UUID
import java.util.concurrent.CompletableFuture

internal interface MultiplayerInvitationActions {
    fun openInvitation(player: Player, lobbyId: UUID)
    fun declineInvitation(player: Player, lobbyId: UUID)
}

/** Multiplayer setup, chat invitation, kit selection, and readiness flow. */
internal class MultiplayerGuiService(
    private val plugin: JavaPlugin,
    private val kits: KitRegistry,
    private val sessions: MultiplayerSessionManager,
    private val duelSessions: DuelSessionManager,
    private val locales: LocaleService,
    private val tasks: LifecycleTaskScope,
    private val targets: DuelTargetDirectory,
    private val localServer: ServerId,
    private val serverNames: ServerDisplayNames,
    private val groupBus: CrossServerGroupBus? = null,
    private val transfer: PlayerTransfer? = null,
    private val arenaDirectory: NetworkArenaDirectory? = null,
    private val playerDataReady: (Player) -> Boolean = { true },
    private val clock: Clock = Clock.systemUTC(),
    private val runtimeSettings: () -> ArcDuelsRuntimeSettings? = { null },
    private val dialogs: PaperDialogRuntime,
    private val preferredArenaSelection: () -> ArenaSelection? = { null },
) : Listener, AutoCloseable, MultiplayerInvitationActions {
    private data class Draft(
        val hostId: UUID,
        val selected: LinkedHashMap<UUID, DuelTarget> = linkedMapOf(),
        var layout: MultiplayerLayout = MultiplayerLayout.FREE_FOR_ALL,
        var kitPolicy: MultiplayerKitPolicy = MultiplayerKitPolicy.SHARED,
        var objective: DuelObjectiveType = DuelObjectiveType.ELIMINATION,
        var hostKit: KitId,
        var sharedKit: KitId,
        var page: Int = 0,
    ) {
        val size: Int get() = selected.size + 1
        val chosenKit: KitId get() = if (kitPolicy == MultiplayerKitPolicy.SHARED) sharedKit else hostKit
        val canInvite: Boolean get() = size in MIN_MULTIPLAYER_PARTICIPANTS..MAX_MULTIPLAYER_PARTICIPANTS &&
            size >= (layout.teamCount ?: 1)
    }

    private data class Lobby(
        val id: UUID,
        val host: NetworkGroupParticipant,
        val members: List<NetworkGroupParticipant>,
        val layout: MultiplayerLayout,
        val kitPolicy: MultiplayerKitPolicy,
        val objective: DuelObjectiveType,
        val sharedKit: KitId?,
        val acceptedKits: MutableMap<UUID, KitId>,
        val expiresAtEpochMillis: Long,
        val arenaServer: ServerId = host.originServer,
        val ready: MutableSet<UUID> = mutableSetOf(),
        var phase: LobbyPhase = LobbyPhase.INVITING,
    ) {
        val hostId: UUID get() = host.playerId.value
        val participants: List<NetworkGroupParticipant> get() = listOf(host) + members
        val participantIds: List<UUID> get() = participants.map { it.playerId.value }
        val networked: Boolean get() = arenaServer != host.originServer || participants.any { it.originServer != host.originServer }
        fun accepted(playerId: UUID): Boolean = playerId in acceptedKits
    }

    private data class RemoteInvite(
        val message: CrossServerGroupMessage,
        var kitId: KitId,
        var accepted: Boolean = false,
        var preparing: Boolean = false,
        var ready: Boolean = false,
    )

    private enum class LobbyPhase { INVITING, PREPARING, STARTING }

    private val drafts = mutableMapOf<UUID, Draft>()
    private val lobbies = mutableMapOf<UUID, Lobby>()
    private val lobbyByPlayer = mutableMapOf<UUID, UUID>()
    private val provisionalKits = mutableMapOf<UUID, KitId>()
    private val remoteInvites = mutableMapOf<UUID, RemoteInvite>()
    private val preparationInFlight = mutableSetOf<Pair<UUID, UUID>>()
    private val preparationRetryScheduled = mutableSetOf<Pair<UUID, UUID>>()
    private val networkSubscription = groupBus?.subscribe { message -> tasks.runSync { onNetworkMessage(message) } }
    // Owned by the lobby visit, including its roster and kit picker, until Back or Close.
    private val shownLobbies = mutableMapOf<UUID, UUID>()

    internal fun activeFlowCount(): Int =
        drafts.size + lobbies.size + remoteInvites.size + preparationInFlight.size + preparationRetryScheduled.size

    private fun view(player: Player) = DuelDialogView(player, locales, dialogs)

    private fun notice(player: Player, key: String) = with(view(player)) {
        drafts.remove(player.uniqueId)
        shownLobbies.remove(player.uniqueId)
        show("group", body = listOf(panel(text("group.$key"))))
    }

    fun open(player: Player) {
        if (!dialogs.ownsCurrentVisit(player)) dialogs.beginFlow(player)
        if (busy(player)) return notice(player, "busy")
        val invite = remoteInvites[player.uniqueId]
        if (invite != null) {
            if (expireRemoteInviteIfNeeded(player, invite)) return notice(player, "unavailable")
            return openLobby(player, invite.message.lobbyId)
        }
        lobbyByPlayer[player.uniqueId]?.let(lobbies::get)?.let { lobby ->
            if (expireLocalLobbyIfNeeded(lobby)) return notice(player, "unavailable")
            return openLobby(player, lobby.id)
        }
        val availableKits = kits.all()
        val firstKit = availableKits.firstOrNull()?.id ?: return notice(player, "no-kits")
        val settings = runtimeSettings()
        val defaultKit = kits.defaultId().takeIf(kits::contains) ?: firstKit
        val draft =
            drafts.getOrPut(player.uniqueId) {
                Draft(
                    hostId = player.uniqueId,
                    layout = settings?.multiplayerDefaultLayout ?: MultiplayerLayout.FREE_FOR_ALL,
                    kitPolicy = settings?.multiplayerDefaultKitPolicy ?: MultiplayerKitPolicy.SHARED,
                    hostKit = defaultKit,
                    sharedKit = defaultKit,
                )
            }
        val available = availableKits.mapTo(mutableSetOf(), DuelKit::id)
        if (draft.hostKit !in available) draft.hostKit = defaultKit
        if (draft.sharedKit !in available) draft.sharedKit = defaultKit
        openSetup(player, draft)
    }

    override fun openInvitation(player: Player, lobbyId: UUID) {
        val localLobby = lobbyByPlayer[player.uniqueId]?.let(lobbies::get)
        if (localLobby?.id == lobbyId && localLobby.phase == LobbyPhase.INVITING && player.uniqueId != localLobby.hostId) {
            if (expireLocalLobbyIfNeeded(localLobby)) return
            dialogs.beginFlow(player)
            openLobby(player, lobbyId)
            return
        }
        val remote = remoteInvites[player.uniqueId]
        if (remote?.message?.lobbyId == lobbyId && !remote.preparing) {
            if (expireRemoteInviteIfNeeded(player, remote)) return
            dialogs.beginFlow(player)
            openLobby(player, lobbyId)
            return
        }
        player.sendMessage(locales.notice(player, "multiplayer.invite-unavailable"))
    }

    override fun declineInvitation(player: Player, lobbyId: UUID) {
        val localLobby = lobbyByPlayer[player.uniqueId]?.let(lobbies::get)
        if (localLobby?.id == lobbyId && localLobby.phase == LobbyPhase.INVITING && player.uniqueId != localLobby.hostId) {
            if (expireLocalLobbyIfNeeded(localLobby)) return
            cancelLobby(localLobby, "multiplayer.declined")
            return
        }
        val remote = remoteInvites[player.uniqueId]
        if (remote?.message?.lobbyId == lobbyId && !remote.preparing) {
            if (expireRemoteInviteIfNeeded(player, remote)) return
            if (!publishResponse(remote.message, player.uniqueId, GroupLobbyResponse.DECLINED, null)) {
                if (shownLobbies[player.uniqueId] == lobbyId && dialogs.ownsCurrentVisit(player)) {
                    openLobby(player, lobbyId, view(player).text("group.network"))
                } else player.sendMessage(locales.notice(player, "multiplayer.network-unavailable"))
                return
            }
            remoteInvites.remove(player.uniqueId, remote)
            closeLobbyDialog(player, lobbyId)
            player.sendMessage(locales.notice(player, "multiplayer.declined-self"))
            return
        }
        player.sendMessage(locales.notice(player, "multiplayer.invite-unavailable"))
    }

    @EventHandler
    fun onQuit(event: PlayerQuitEvent) {
        shownLobbies.remove(event.player.uniqueId)
        drafts.remove(event.player.uniqueId)
        remoteInvites[event.player.uniqueId]?.let { invite ->
            if (!invite.preparing) publishResponse(invite.message, event.player.uniqueId, GroupLobbyResponse.DECLINED, null)
            remoteInvites.remove(event.player.uniqueId, invite)
        }
        lobbyByPlayer[event.player.uniqueId]?.let(lobbies::get)?.takeIf { it.phase == LobbyPhase.INVITING || (it.phase == LobbyPhase.PREPARING && event.player.uniqueId !in it.ready) }
            ?.let { cancelLobby(it, "multiplayer.player-left") }
    }

    @EventHandler
    fun onJoin(event: PlayerJoinEvent) {
        lobbies.values.firstOrNull { it.phase == LobbyPhase.PREPARING && event.player.uniqueId in it.participantIds }
            ?.let(::scheduleNetworkStartCheck)
    }

    /** Draft and waiting room share the group visit. Sending invites retires the draft atomically. */
    private fun openSetup(player: Player, draft: Draft, warning: Component? = null) {
        if (drafts[player.uniqueId] !== draft || player.uniqueId in lobbyByPlayer || player.uniqueId in remoteInvites) {
            drafts.remove(player.uniqueId)
            return open(player)
        }
        if (busy(player)) return notice(player, "busy")
        if (!kits.contains(draft.chosenKit)) return open(player)
        val kit = kits.get(draft.chosenKit)
        with(view(player)) {
            val body = buildList {
                add(facts(
                    text("group.players") to participantCount(draft.size),
                    *ruleFacts(player, draft.layout, draft.objective, draft.kitPolicy, kit),
                ))
                if (warning != null) add(panel(warning))
            }
            val actions = buildList {
                add(action("players", 0x10A000, text("group.actions.players")) { openPlayers(player, draft) })
                add(action("layout", 0x10A012, text("group.actions.layout"), text("group.teams")) {
                    openLayout(player, draft)
                })
                add(action("objective", 0x10A014, text("group.actions.objective")) { openObjectives(player, draft) })
                if (draft.objective.controlledKit() == null) {
                    add(action("equipment", 0x10A01E, text("group.actions.equipment"), kitTip(kit)) {
                        openPolicy(player, draft)
                    })
                } else add(landscape("fill_equipment"))
                if (draft.canInvite) {
                    add(action("invite", 0xF9062, text("group.actions.invite"), text("group.confirm-tip")) {
                        createLobby(player, draft)
                    })
                    add(action("roster", 0x10A018, text("group.actions.roster")) {
                        openDraftRoster(player, draft)
                    })
                } else {
                    add(landscape("fill_invite"))
                    add(landscape("fill_roster"))
                }
            }
            show("group", body = body, buttons = actions, reopen = { openSetup(player, draft) },
                onDismiss = { if (drafts[player.uniqueId] === draft) drafts.remove(player.uniqueId) })
        }
    }

    private fun DuelDialogView.participantCount(size: Int): Component =
        text(if (size < MIN_MULTIPLAYER_PARTICIPANTS) "group.need-more" else "group.count",
            LocaleService.text("count", size), LocaleService.text("total", MAX_MULTIPLAYER_PARTICIPANTS),
            LocaleService.text("min", MIN_MULTIPLAYER_PARTICIPANTS))

    private fun DuelDialogView.ruleFacts(
        player: Player,
        layout: MultiplayerLayout,
        objective: DuelObjectiveType,
        policy: MultiplayerKitPolicy,
        kit: DuelKit,
    ): Array<Pair<Component, Component>> = arrayOf(
        text("group.format") to locales.component(player, layoutKey(layout)),
        text("group.objective") to text("modes.${objective.key}.name"),
        kitFact(objective, policy, kit),
    )

    private fun DuelDialogView.kitFact(
        objective: DuelObjectiveType,
        policy: MultiplayerKitPolicy,
        kit: DuelKit,
    ): Pair<Component, Component> {
        val label = when {
            objective.controlledKit() != null -> "fixed-kit"
            policy == MultiplayerKitPolicy.SHARED -> "shared-kit"
            else -> "personal-kit"
        }
        return text("group.$label") to kitLabel(kit)
    }

    private fun available(hostId: UUID, target: DuelTarget): Boolean {
        val id = target.uniqueId
        if (id == hostId || id in lobbyByPlayer || id in remoteInvites) return false
        if (!target.local) return true
        val player = plugin.server.getPlayer(id) ?: return false
        return available(player)
    }

    private fun available(player: Player): Boolean = player.isOnline && player.hasPermission(USE_PERMISSION) && !busy(player)

    /** Retain the displayed name and server as well as the UUID until the host commits. */
    private fun pruneSelection(draft: Draft): Boolean =
        draft.selected.entries.removeIf { (id, displayed) ->
            targets.find(id) != displayed || !available(draft.hostId, displayed)
        }

    private fun openPlayers(player: Player, draft: Draft, warning: Component? = null) {
        val changed = pruneSelection(draft)
        val candidates = targets.players().filter { available(draft.hostId, it) }
        val choices = pageWindow(candidates, draft.page, PLAYERS_PER_PAGE)
        draft.page = choices.index
        with(view(player)) {
            val summary = when {
                changed -> text("group.changed")
                warning != null -> warning
                candidates.isEmpty() -> text("group.no-players")
                else -> text("group.picked", LocaleService.component("count", participantCount(draft.size)))
            }
            val buttons = buildList {
                choices.items.forEachIndexed { index, target ->
                    val id = target.uniqueId
                    val selected = id in draft.selected
                    val team = draft.layout.teamCount?.takeIf { selected }?.let { (draft.selected.keys.indexOf(id) + 1) % it + 1 }
                    val server = LocaleService.component("server", serverNames.display(target.server))
                    val tip = if (team != null) text("group.selected-team", LocaleService.text("team", team), server)
                        else text("targets.server", server)
                    add(action("player_$index", 0x10A000, choice(Component.text(target.name), selected), tip) {
                        val problem = when {
                            selected -> { draft.selected.remove(id); null }
                            targets.find(id) != target || !available(draft.hostId, target) -> text("group.changed")
                            draft.size >= MAX_MULTIPLAYER_PARTICIPANTS ->
                                text("group.full", LocaleService.text("max", MAX_MULTIPLAYER_PARTICIPANTS))
                            else -> { draft.selected[id] = target; null }
                        }
                        openPlayers(player, draft, problem)
                    })
                }
                page(choices) { draft.page = it; openPlayers(player, draft) }
            }
            show("group_players", title("group_players", choices), listOf(panel(summary)), buttons,
                reopen = { openPlayers(player, draft) })
        }
    }

    private fun openLayout(player: Player, draft: Draft) = with(view(player)) {
        val buttons = MultiplayerLayout.entries.map { layout ->
            action(layout.name.lowercase(), 0x10A012, choice(locales.component(player, layoutKey(layout)), draft.layout == layout)) {
                if (draft.layout != layout) draft.layout = layout
                openSetup(player, draft)
            }
        }
        show("group_layout", body = listOf(panel(text("group.teams"))), buttons = buttons)
    }

    private fun openObjectives(player: Player, draft: Draft) = with(view(player)) {
        val buttons = DuelObjectiveType.entries.filter { it.controlledKit()?.let(kits::contains) != false }.map { objective ->
            val tip = if (objective == DuelObjectiveType.KING_OF_THE_HILL) "group.koth" else "modes.${objective.key}.tip"
            action(objective.key, objective.icon, choice(text("modes.${objective.key}.name"), draft.objective == objective),
                text(tip)) {
                val fixedKit = objective.controlledKit()
                if (fixedKit != null && !kits.contains(fixedKit)) return@action openSetup(player, draft, text("group.no-kits"))
                if (draft.objective != objective) {
                    draft.objective = objective
                    if (fixedKit != null) {
                        draft.kitPolicy = MultiplayerKitPolicy.SHARED
                        draft.sharedKit = fixedKit
                        draft.hostKit = fixedKit
                    }
                }
                openSetup(player, draft)
            }
        }
        show("group_objectives", buttons = buttons)
    }

    private fun openPolicy(player: Player, draft: Draft): Unit = with(view(player)) {
        val kit = kits.get(draft.chosenKit)
        val buttons = buildList {
            MultiplayerKitPolicy.entries.forEach { policy ->
                val key = policy.name.lowercase()
                val tip = if (policy == MultiplayerKitPolicy.SHARED) "shared-tip" else "personal-tip"
                add(action(key, if (policy == MultiplayerKitPolicy.SHARED) 0x10A012 else 0x10A000,
                    choice(text("group.$key"), draft.kitPolicy == policy), text("group.$tip")) {
                    if (draft.kitPolicy != policy) draft.kitPolicy = policy
                    openPolicy(player, draft)
                })
            }
            add(action("kits", 0x10A01E, text("group.actions.kits"), kitTip(kit)) {
                openKits(player, draft.chosenKit) { selection ->
                    if (draft.kitPolicy == MultiplayerKitPolicy.SHARED) draft.sharedKit = selection else draft.hostKit = selection
                    openSetup(player, draft)
                }
            })
        }
        show("group_policy", body = listOf(facts(kitFact(draft.objective, draft.kitPolicy, kit))),
            buttons = buttons, reopen = { openPolicy(player, draft) })
    }

    private fun openKits(player: Player, selected: KitId, requestedPage: Int = 0, choose: (KitId) -> Unit) {
        val choices = pageWindow(kits.all(), requestedPage, KITS_PER_PAGE)
        with(view(player)) {
            val buttons = buildList {
                choices.items.forEachIndexed { index, kit ->
                    add(action("kit_$index", kitIcon(kit), choice(kitLabel(kit), selected == kit.id), kitTip(kit)) {
                        if (kits.contains(kit.id)) choose(kit.id) else open(player)
                    })
                }
                page(choices) { openKits(player, selected, it, choose) }
            }
            show("group_kits", title("group_kits", choices), buttons = buttons)
        }
    }

    private fun choice(label: Component, selected: Boolean): Component =
        if (selected) Component.text("✔ ", SELECTED).append(label.color(SELECTED)) else label.color(NamedTextColor.WHITE)

    private fun createLobby(host: Player, draft: Draft) {
        val invitationTimeoutMillis =
            runtimeSettings()?.multiplayerInvitationTimeout?.toMillis()
                ?: INVITE_TIMEOUT_TICKS * MILLIS_PER_TICK
        if (drafts[host.uniqueId] !== draft || busy(host) || host.uniqueId in lobbyByPlayer ||
            host.uniqueId in remoteInvites || !kits.contains(draft.chosenKit)) {
            return openSetup(host, draft)
        }
        if (pruneSelection(draft) || !draft.canInvite) return openSetup(host, draft, view(host).text("group.changed"))
        val total = draft.size
        val plannedRoster = roster(draft)
        val arenaServer = selectArenaServer(plannedRoster)
        if (arenaServer == null) {
            DuelLog.info(
                "multiplayer-lobby-refused",
                host,
                "reason=no_arena_capacity participants={} layout={}",
                total,
                draft.layout,
            )
            return openSetup(host, draft, view(host).text("group.capacity", LocaleService.text("players", total)))
        }
        val memberProfiles = draft.selected.values.map { NetworkGroupParticipant(PlayerId(it.uniqueId), it.name, it.server) }
        val localMembers = memberProfiles.filter { it.originServer == localServer }.map { participant ->
            plugin.server.getPlayer(participant.playerId.value)
                ?: return openSetup(host, draft, view(host).text("group.changed"))
        }
        if ((arenaServer != localServer || memberProfiles.any { it.originServer != localServer }) && (groupBus == null || transfer == null)) {
            return openSetup(host, draft, view(host).text("group.network"))
        }
        val hostProfile = NetworkGroupParticipant(PlayerId(host.uniqueId), host.name, localServer)
        val lobby = Lobby(
            id = UUID.randomUUID(),
            host = hostProfile,
            members = memberProfiles,
            layout = draft.layout,
            kitPolicy = draft.kitPolicy,
            objective = draft.objective,
            sharedKit = draft.sharedKit.takeIf { draft.kitPolicy == MultiplayerKitPolicy.SHARED },
            acceptedKits = mutableMapOf(host.uniqueId to draft.chosenKit),
            expiresAtEpochMillis = clock.millis() + invitationTimeoutMillis,
            arenaServer = arenaServer,
        )
        lobbies[lobby.id] = lobby
        lobby.participantIds.forEach { lobbyByPlayer[it] = lobby.id }
        drafts.remove(host.uniqueId)
        localMembers.forEach { member ->
            sendInvitation(member, lobby.id, host.name, lobby.participantIds.size, lobby.layout)
        }
        DuelLog.info(
            "multiplayer-lobby-created",
            MatchId(lobby.id),
            "participants={} network={} layout={} kit_policy={}",
            lobby.participantIds.size,
            lobby.networked,
            lobby.layout,
            lobby.kitPolicy,
        )
        val offersPublished = lobby.members.filter { it.originServer != localServer }.all { member ->
            publish(groupMessage(lobby, GroupLobbyMessageType.OFFER, targetId = member.playerId))
        }
        if (!offersPublished) {
            cancelLobby(lobby, "multiplayer.network-unavailable")
            drafts[host.uniqueId] = draft
            return openSetup(host, draft, view(host).text("group.network"))
        }
        openLobby(host, lobby.id)
        scheduleLocalLobbyExpiry(lobby)
    }

    private fun selectArenaServer(roster: MultiplayerRoster): ServerId? {
        val requiredKits = roster.participants.map { it.kitId }.distinct()
        val rules =
            DuelRules(
                DuelMode.KIT,
                requiredKits.first(),
                objective = roster.rules.objective,
                modifiers =
                    if (roster.rules.objective.isHitRace) {
                        ru.ruscrafting.duels.domain.CombatModifiers(
                            projectiles = false,
                            consumables = false,
                            enderPearls = false,
                            naturalRegeneration = false,
                        )
                    } else {
                        ru.ruscrafting.duels.domain.CombatModifiers()
                    },
            )
        val preference = preferredArenaSelection()
        val candidates =
            arenaDirectory?.activeNodes().orEmpty().filter { node ->
                node.server != localServer &&
                    requiredKits.all { node.kitFingerprints[it] == kits.fingerprint(it) } &&
                    node.arenas.any { it.available && it.supports(rules) }
            }
        val preferredRemote =
            preference?.takeIf { it.serverId != localServer }?.let { preferred ->
                candidates.firstOrNull { node ->
                    node.server == preferred.serverId &&
                        node.arenas.any { it.id == preferred.arenaId && it.available && it.supports(rules) }
                }
            }
        if (preferredRemote != null) return preferredRemote.server
        if (sessions.hasAvailableArenaCapacity(roster)) return localServer
        return candidates
            .sortedWith(compareBy<ru.ruscrafting.duels.redis.ArenaNodeStatus> { it.queuedPairs }.thenBy { it.server.value })
            .firstOrNull()
            ?.server
    }

    private fun receiveArenaStartStatus(message: CrossServerGroupMessage) {
        if (message.hostServer != localServer) return
        val lobby = lobbies[message.lobbyId]?.takeIf { sameLobby(it, message) && it.phase == LobbyPhase.PREPARING } ?: return
        if (message.type == GroupLobbyMessageType.STARTED) {
            removeLobby(lobby)
        } else {
            cancelLobby(lobby, "multiplayer.start-failed")
        }
    }

    private fun sendInvitation(
        player: Player,
        lobbyId: UUID,
        hostName: String,
        participantCount: Int,
        layout: MultiplayerLayout,
    ) {
        val summary =
            locales.component(
                player,
                "multiplayer.invited",
                LocaleService.text("player", hostName),
                LocaleService.text("players", participantCount),
                LocaleService.component("layout", locales.component(player, layoutKey(layout))),
            )
        val open =
            locales.component(player, "multiplayer.invite-open")
                .clickEvent(ClickEvent.runCommand("/duel group open $lobbyId"))
                .hoverEvent(HoverEvent.showText(locales.component(player, "multiplayer.invite-open-hover")))
        val decline =
            locales.component(player, "multiplayer.invite-decline")
                .clickEvent(ClickEvent.runCommand("/duel group decline $lobbyId"))
                .hoverEvent(HoverEvent.showText(locales.component(player, "multiplayer.invite-decline-hover")))
        player.sendMessage(
            locales.frameNotice(
                player,
                summary.append(Component.newline()).append(open).append(Component.newline()).append(decline),
            ),
        )
    }

    /** Only the host server knows all replies. Other servers can confirm their own player's choice. */
    private data class Invitation(
        val id: UUID,
        val participants: List<NetworkGroupParticipant>,
        val arena: ServerId,
        val layout: MultiplayerLayout,
        val objective: DuelObjectiveType,
        val policy: MultiplayerKitPolicy,
        val kit: DuelKit,
        val host: Boolean,
        val accepted: Boolean,
        val replies: Set<UUID>?,
    ) {
        val canChoose: Boolean get() = !accepted && policy == MultiplayerKitPolicy.PER_PLAYER
    }

    /** Recheck membership, phase, wall clock and the exact loadout before any invited-player action. */
    private fun invitation(player: Player, id: UUID): Invitation? {
        val key = player.uniqueId
        val lobby = lobbies[id]?.takeIf { lobbyByPlayer[key] == id }
        if (lobby != null) {
            if (expireLocalLobbyIfNeeded(lobby)) return null
            if (lobby.phase != LobbyPhase.INVITING) {
                notice(player, "preparing")
                return null
            }
            val chosen = lobby.sharedKit ?: lobby.acceptedKits[key] ?: provisionalKits[key] ?: kits.all().firstOrNull()?.id
            if (chosen == null || !kits.contains(chosen)) {
                cancelLobby(lobby, "multiplayer.invite-unavailable")
                return null
            }
            return Invitation(id, lobby.participants, lobby.arenaServer, lobby.layout, lobby.objective, lobby.kitPolicy,
                kits.get(chosen), lobby.hostId == key, lobby.accepted(key), lobby.acceptedKits.keys)
        }
        val remote = remoteInvites[key]?.takeIf { it.message.lobbyId == id }
        if (remote == null) {
            closeLobbyDialog(player, id)
            return null
        }
        if (expireRemoteInviteIfNeeded(player, remote)) return null
        if (remote.preparing) {
            notice(player, "preparing")
            return null
        }
        val offer = remote.message
        if (!kits.contains(remote.kitId)) {
            remoteInvites.remove(key, remote)
            publishResponse(offer, key, GroupLobbyResponse.FAILED, null)
            closeLobbyDialog(player, id)
            player.sendMessage(locales.notice(player, "multiplayer.invite-unavailable"))
            return null
        }
        return Invitation(id, offer.participants, offer.arenaServer, offer.layout, offer.objective, offer.kitPolicy,
            kits.get(remote.kitId), host = false, accepted = remote.accepted, replies = null)
    }

    private fun openLobby(player: Player, id: UUID, warning: Component? = null) {
        drafts.remove(player.uniqueId)
        val offer = invitation(player, id) ?: return
        shownLobbies[player.uniqueId] = id
        with(view(player)) {
            val info = buildList {
                if (!offer.host) add(text("group.host") to Component.text(offer.participants.first().name, NamedTextColor.WHITE))
                if (offer.accepted && offer.replies != null) {
                    add(text("group.ready") to text("group.count", LocaleService.text("count", offer.replies.size),
                        LocaleService.text("total", offer.participants.size)))
                } else {
                    add(text("group.players") to text("results.value", LocaleService.text("value", offer.participants.size)))
                }
                addAll(ruleFacts(player, offer.layout, offer.objective, offer.policy, offer.kit))
                if (offer.arena != localServer) add(text("group.arena") to serverNames.display(offer.arena))
            }
            val body = buildList {
                add(facts(*info.toTypedArray()))
                if (warning != null) add(panel(warning))
                else if (offer.accepted && !offer.host) add(panel(text("group.confirmed")))
            }
            val buttons = buildList {
                if (!offer.accepted) {
                    add(action("accept", 0xF9060, text("group.actions.accept"), kitTip(offer.kit)) {
                        accept(player, offer)
                    })
                }
                if (offer.canChoose) {
                    add(action("kits", 0x10A01E, text("group.actions.kits"), kitTip(offer.kit)) {
                        val current = invitation(player, id) ?: return@action
                        if (!current.canChoose) return@action openLobby(player, id)
                        openKits(player, current.kit.id) { chosen ->
                            val latest = invitation(player, id) ?: return@openKits
                            if (latest.canChoose) {
                                val remote = remoteInvites[player.uniqueId]
                                if (remote == null) provisionalKits[player.uniqueId] = chosen else remote.kitId = chosen
                            }
                            openLobby(player, id)
                        }
                    })
                }
                val roster = if (offer.replies == null) "roster" else "replies"
                add(action("roster", 0x10A018, text("group.actions.$roster")) { openLobbyRoster(player, id) })
                val leave = when {
                    offer.host -> "cancel"
                    offer.accepted -> "leave"
                    else -> "decline"
                }
                add(action(leave, 0xF9071, text("group.actions.$leave"), text("group.cancel-tip")) {
                    if (invitation(player, id) == null) return@action
                    if (offer.host) cancelLobby(lobbies.getValue(id), "multiplayer.cancelled")
                    else declineInvitation(player, id)
                })
            }
            val title = if (offer.accepted) "group_lobby" else "group_invitation"
            show("group", text("titles.$title"), body, buttons, reopen = { openLobby(player, id) },
                onDismiss = { shownLobbies.remove(player.uniqueId, id) })
        }
    }

    private fun accept(player: Player, displayed: Invitation) {
        val id = displayed.id
        val current = invitation(player, id) ?: return
        if (current.accepted || current.kit !== displayed.kit) return openLobby(player, id)
        if (busy(player)) return openLobby(player, id, view(player).text("group.busy"))
        val key = player.uniqueId
        val remote = remoteInvites[key]
        if (remote != null) {
            if (!publishResponse(remote.message, key, GroupLobbyResponse.ACCEPTED, current.kit.id)) {
                return openLobby(player, id, view(player).text("group.network"))
            }
            remote.accepted = true
            return openLobby(player, id)
        }
        val lobby = lobbies.getValue(id)
        provisionalKits.remove(key)
        lobby.acceptedKits[key] = current.kit.id
        DuelLog.info("multiplayer-participant-accepted", MatchId(id), player, "ready={}/{}",
            lobby.acceptedKits.size, lobby.participantIds.size)
        onAccepted(lobby, player)
    }

    private fun onAccepted(lobby: Lobby, responder: Player? = null) {
        if (lobby.acceptedKits.size == lobby.participantIds.size) return prepareOrStartLobby(lobby)
        // Reopening another viewer's dialog invalidates their in-flight Accept, Leave, Cancel or Back.
        if (responder != null) openLobby(responder, lobby.id)
    }

    private fun openDraftRoster(player: Player, draft: Draft, page: Int = 0) {
        if (pruneSelection(draft)) return openSetup(player, draft, view(player).text("group.changed"))
        val participants = (listOf(targets.local(player)) + draft.selected.values).map {
            NetworkGroupParticipant(PlayerId(it.uniqueId), it.name, it.server)
        }
        showRoster(player, participants, draft.layout, null, page) { openDraftRoster(player, draft, it) }
    }

    private fun openLobbyRoster(player: Player, id: UUID, page: Int = 0) {
        val offer = invitation(player, id) ?: return
        showRoster(player, offer.participants, offer.layout, offer.replies, page) { openLobbyRoster(player, id, it) }
    }

    private fun showRoster(
        player: Player,
        participants: List<NetworkGroupParticipant>,
        layout: MultiplayerLayout,
        replies: Set<UUID>?,
        requestedPage: Int,
        navigate: (Int) -> Unit,
    ) {
        val choices = pageWindow(participants.withIndex().toList(), requestedPage, ROSTER_PER_PAGE)
        with(view(player)) {
            val playerHeading = text("group.player")
            val columns = buildList {
                val heading = if (layout.teamCount == null) playerHeading
                    else text("group.team").append(Component.text(" · ")).append(playerHeading)
                add(heading to 116)
                add(text("group.server") to 62)
                if (replies != null) add(text("group.status") to 44)
            }
            val rows = choices.items.map { (index, member) ->
                buildList {
                    val name = Component.text(member.name, if (member.playerId.value == player.uniqueId) SELF else NamedTextColor.WHITE)
                    val team = layout.teamCount?.let { index % it + 1 }
                    add(if (team == null) name else text("results.value", LocaleService.text("value", "$team · ")).append(name))
                    add(serverNames.display(member.originServer))
                    if (replies != null) add(text(if (member.playerId.value in replies) "group.accepted" else "group.waiting"))
                }
            }
            val table = DialogTables.filledBody(rows, columns.map { it.first },
                296, columns.map { it.second }, DialogTables.PanelSkin.NAVY)
            val columnsCount = if (choices.totalPages == 1) 1 else 2
            val buttons = buildList {
                if (replies != null) {
                    add(action("refresh", 0xF9072, text("group.actions.refresh"), width = if (columnsCount == 1) 200 else 143) {
                        navigate(choices.index)
                    })
                }
                page(choices, navigate)
            }
            show("group_roster", title("group_roster", choices), listOf(table), buttons, columnsCount)
        }
    }

    private fun prepareOrStartLobby(lobby: Lobby) {
        val locals = lobby.participants.filter { it.originServer == localServer }
        val online = locals.mapNotNull { plugin.server.getPlayer(it.playerId.value) }
        if (online.size != locals.size || online.any { !available(it) }) return cancelLobby(lobby, "multiplayer.player-left")
        if (lobby.networked) return beginNetworkPreparation(lobby)
        val roster = roster(lobby)
        removeLobby(lobby)
        online.forEach { closeLobbyDialog(it, lobby.id) }
        DuelLog.info("multiplayer-start-attempt", MatchId(lobby.id), "network=false participants={}", online.size)
        sessions.start(roster, online.associateBy { PlayerId(it.uniqueId) }).whenCompleteSync(tasks) { _, failure ->
            if (failure != null) {
                val cause = failure.multiplayerRootCause()
                val reason = cause.multiplayerStartFailure()
                DuelLog.warn(
                    "multiplayer-start-failed",
                    MatchId(lobby.id),
                    "network=false reason={} error_type={} error={}",
                    reason.code,
                    cause.javaClass.simpleName,
                    cause.message,
                )
                online.filter(Player::isOnline).forEach { player ->
                    player.sendMessage(locales.notice(player, reason.localeKey, LocaleService.text("players", online.size)))
                }
            } else {
                DuelLog.info("multiplayer-started", MatchId(lobby.id), "network=false participants={}", online.size)
            }
        }
    }

    private fun cancelLobby(lobby: Lobby, key: String, publishNetwork: Boolean = true) {
        if (publishNetwork && lobby.networked && groupBus != null) {
            publish(groupMessage(lobby, GroupLobbyMessageType.CANCEL))
        }
        lobby.participantIds.mapNotNull(plugin.server::getPlayer).forEach { player ->
            closeLobbyDialog(player, lobby.id)
            player.sendMessage(locales.notice(player, key))
        }
        removeLobby(lobby)
        if (lobby.phase != LobbyPhase.INVITING) recoverNetworkParticipants(lobby)
    }

    private fun beginNetworkPreparation(lobby: Lobby) {
        if (lobby.phase != LobbyPhase.INVITING) return
        lobby.phase = LobbyPhase.PREPARING
        lobby.participantIds.mapNotNull(plugin.server::getPlayer).forEach { player ->
            closeLobbyDialog(player, lobby.id)
            player.sendMessage(locales.notice(player, "multiplayer.preparing"))
        }
        DuelLog.info("multiplayer-preparing", MatchId(lobby.id), "participants={}", lobby.participantIds.size)
        if (lobby.arenaServer == localServer) {
            duelSessions.expectNetworkPlayers(lobby.participants.filter { it.originServer != localServer }.map(NetworkGroupParticipant::playerId))
        }
        if (!publish(groupMessage(lobby, GroupLobbyMessageType.PREPARE))) {
            cancelLobby(lobby, "multiplayer.network-unavailable")
            return
        }
        scheduleNetworkStartCheck(lobby)
    }

    private fun scheduleNetworkStartCheck(lobby: Lobby) {
        if (lobbies[lobby.id] !== lobby || lobby.phase != LobbyPhase.PREPARING) return
        tasks.runLater(NETWORK_START_POLL_TICKS) {
            if (lobbies[lobby.id] !== lobby || lobby.phase != LobbyPhase.PREPARING) return@runLater
            if (clock.millis() >= lobby.expiresAtEpochMillis) {
                cancelLobby(lobby, "multiplayer.expired")
                return@runLater
            }
            if (lobby.arenaServer != localServer) {
                scheduleNetworkStartCheck(lobby)
                return@runLater
            }
            val online = lobby.participantIds.mapNotNull(plugin.server::getPlayer)
            if (lobby.ready.size == lobby.participantIds.size && online.size == lobby.participantIds.size && online.all(playerDataReady)) {
                startNetworkLobby(lobby, online)
            } else {
                scheduleNetworkStartCheck(lobby)
            }
        }
    }

    private fun startNetworkLobby(lobby: Lobby, online: List<Player>) {
        if (lobby.phase != LobbyPhase.PREPARING) return
        if (online.any { !it.hasPermission(USE_PERMISSION) || sessions.isEngaged(it) }) return cancelLobby(lobby, "multiplayer.player-left")
        lobby.phase = LobbyPhase.STARTING
        val roster = roster(lobby)
        val origins = lobby.participants.associate { it.playerId to it.originServer }
        removeLobby(lobby)
        DuelLog.info("multiplayer-start-attempt", MatchId(lobby.id), "network=true participants={}", online.size)
        sessions.startNetwork(MatchId(lobby.id), roster, online.associateBy { PlayerId(it.uniqueId) }, origins)
            .whenCompleteSync(tasks) { _, failure ->
                duelSessions.stopExpectingNetworkPlayers(origins.keys)
                if (failure != null) {
                    val cause = failure.multiplayerRootCause()
                    val reason = cause.multiplayerStartFailure()
                    DuelLog.warn(
                        "multiplayer-start-failed",
                        MatchId(lobby.id),
                        "network=true reason={} error_type={} error={}",
                        reason.code,
                        cause.javaClass.simpleName,
                        cause.message,
                    )
                    publish(groupMessage(lobby, GroupLobbyMessageType.CANCEL))
                    online.filter(Player::isOnline).forEach { player ->
                        player.sendMessage(locales.notice(player, reason.localeKey, LocaleService.text("players", online.size)))
                    }
                    recoverNetworkParticipants(lobby)
                } else {
                    DuelLog.info("multiplayer-started", MatchId(lobby.id), "network=true participants={}", online.size)
                }
            }
    }

    private fun roster(lobby: Lobby): MultiplayerRoster =
        MultiplayerRoster(
            MultiplayerRules(lobby.layout, lobby.kitPolicy, lobby.sharedKit, modifiers = defaultMultiplayerModifiers(lobby.objective), objective = lobby.objective),
            lobby.participantIds.mapIndexed { index, playerId ->
                MultiplayerParticipant(
                    playerId = PlayerId(playerId),
                    team = lobby.layout.teamCount?.let { index % it + 1 },
                    kitId = requireNotNull(lobby.acceptedKits[playerId]),
                )
            },
        )

    private fun roster(draft: Draft): MultiplayerRoster {
        val kitId = draft.chosenKit
        return MultiplayerRoster(
            MultiplayerRules(
                draft.layout,
                draft.kitPolicy,
                draft.sharedKit.takeIf { draft.kitPolicy == MultiplayerKitPolicy.SHARED },
                modifiers = defaultMultiplayerModifiers(draft.objective),
                objective = draft.objective,
            ),
            (listOf(draft.hostId) + draft.selected.keys).mapIndexed { index, playerId ->
                MultiplayerParticipant(
                    playerId = PlayerId(playerId),
                    team = draft.layout.teamCount?.let { index % it + 1 },
                    kitId = kitId,
                )
            },
        )
    }

    private fun recoverNetworkParticipants(lobby: Lobby) {
        duelSessions.stopExpectingNetworkPlayers(lobby.participants.map(NetworkGroupParticipant::playerId))
        lobby.participants.forEach { participant ->
            val player = plugin.server.getPlayer(participant.playerId.value) ?: return@forEach
            if (!duelSessions.requestRecovery(player)) duelSessions.handleJoin(player)
        }
    }

    private fun onNetworkMessage(message: CrossServerGroupMessage) {
        when (message.type) {
            GroupLobbyMessageType.OFFER -> receiveOffer(message)
            GroupLobbyMessageType.RESPONSE -> receiveResponse(message)
            GroupLobbyMessageType.PREPARE -> receivePreparation(message)
            GroupLobbyMessageType.READY -> receiveReady(message)
            GroupLobbyMessageType.CANCEL -> receiveCancellation(message)
            GroupLobbyMessageType.STARTED, GroupLobbyMessageType.START_FAILED -> receiveArenaStartStatus(message)
        }
    }

    private fun receiveOffer(message: CrossServerGroupMessage) {
        val targetId = requireNotNull(message.targetId)
        if (message.participant(targetId).originServer != localServer) return
        val now = clock.millis()
        if (now >= message.expiresAtEpochMillis || !message.hasAcceptableFutureDeadline(now)) {
            publishResponse(message, targetId.value, GroupLobbyResponse.FAILED, null)
            return
        }
        val player = plugin.server.getPlayer(targetId.value)
        if (player == null || !available(player) || player.uniqueId in lobbyByPlayer || player.uniqueId in remoteInvites) {
            publishResponse(message, targetId.value, GroupLobbyResponse.FAILED, null)
            return
        }
        val availableKits = kits.all()
        val initialKit = message.sharedKitId ?: availableKits.firstOrNull()?.id
        val requiredKit = message.objective.controlledKit()
        if (initialKit == null || !kits.contains(initialKit) || (requiredKit != null && message.sharedKitId != requiredKit)) {
            DuelLog.warn(
                "multiplayer-offer-rejected",
                MatchId(message.lobbyId),
                player,
                "reason=unknown_kit policy={}",
                message.kitPolicy,
            )
            publishResponse(message, targetId.value, GroupLobbyResponse.FAILED, null)
            player.sendMessage(locales.notice(player, "multiplayer.invite-unavailable"))
            return
        }
        val invite = RemoteInvite(message, initialKit)
        remoteInvites[player.uniqueId] = invite
        sendInvitation(player, message.lobbyId, message.participants.first().name, message.participants.size, message.layout)
        val remainingTicks =
            millisToTicksCeil(message.expiresAtEpochMillis - clock.millis())
                .coerceIn(1L, MAX_INVITE_TIMEOUT_TICKS)
        scheduleRemoteInviteExpiry(player, invite, remainingTicks)
    }

    private fun receiveResponse(message: CrossServerGroupMessage) {
        if (message.hostServer != localServer) return
        val lobby = lobbies[message.lobbyId] ?: return
        if (expireLocalLobbyIfNeeded(lobby)) return
        if (lobby.phase == LobbyPhase.STARTING || !sameLobby(lobby, message)) return
        val targetId = requireNotNull(message.targetId).value
        when (message.response) {
            GroupLobbyResponse.ACCEPTED -> {
                if (lobby.phase != LobbyPhase.INVITING || lobby.accepted(targetId) || message.sourceServer == localServer) return
                val kitId = requireNotNull(message.kitId)
                if (!kits.contains(kitId) || (lobby.sharedKit != null && lobby.sharedKit != kitId)) {
                    cancelLobby(lobby, "multiplayer.player-left")
                    return
                }
                lobby.acceptedKits[targetId] = kitId
                DuelLog.info(
                    "multiplayer-participant-accepted",
                    MatchId(lobby.id),
                    "ready={}/{} remote=true",
                    lobby.acceptedKits.size,
                    lobby.participantIds.size,
                )
                onAccepted(lobby)
            }
            GroupLobbyResponse.DECLINED -> if (lobby.phase == LobbyPhase.INVITING) cancelLobby(lobby, "multiplayer.declined")
            GroupLobbyResponse.FAILED -> cancelLobby(lobby, "multiplayer.player-left")
            null -> Unit
        }
    }

    /** Legacy shared-kit preparations omit the per-player map. Personal choices always require an exact match. */
    private fun CrossServerGroupMessage.chosenKit(player: PlayerId): KitId? = participantKits[player] ?: sharedKitId

    private fun receivePreparation(message: CrossServerGroupMessage) {
        val now = clock.millis()
        if (now >= message.expiresAtEpochMillis) return
        val localParticipants = message.participants.filter { it.originServer == localServer }
        if (localParticipants.isEmpty()) return
        if (!message.hasAcceptableFutureDeadline(now)) {
            localParticipants.forEach { participant ->
                plugin.server.getPlayer(participant.playerId.value)?.let {
                    publishResponse(message, participant.playerId.value, GroupLobbyResponse.FAILED, null)
                }
            }
            return
        }
        val authorized =
            if (localServer == message.hostServer) {
                lobbies[message.lobbyId]?.let { lobby ->
                    lobby.phase == LobbyPhase.PREPARING && sameLobby(lobby, message) &&
                        lobby.acceptedKits.all { (id, kit) -> message.chosenKit(PlayerId(id)) == kit }
                } == true
            } else {
                localParticipants.all { participant ->
                    val invite = remoteInvites[participant.playerId.value]
                    invite != null && invite.accepted && sameLobby(invite.message, message) &&
                        message.chosenKit(participant.playerId) == invite.kitId
                }
            }
        if (!authorized) {
            localParticipants.forEach { participant ->
                plugin.server.getPlayer(participant.playerId.value)?.let {
                    publishResponse(message, participant.playerId.value, GroupLobbyResponse.FAILED, null)
                }
            }
            return
        }
        localParticipants.forEach { participant ->
            val player = plugin.server.getPlayer(participant.playerId.value)
            if (player == null) {
                publishResponse(message, participant.playerId.value, GroupLobbyResponse.FAILED, null)
                return@forEach
            }
            val key = message.lobbyId to player.uniqueId
            // A delayed peer (or a duplicate PREPARE) can revisit a completed snapshot after
            // the in-flight guard has been released. READY is final for this exact offer.
            if (lobbies[message.lobbyId]?.ready?.contains(player.uniqueId) == true) return@forEach
            remoteInvites[player.uniqueId]?.let { invite ->
                if (invite.ready) return@forEach
                if (!invite.accepted) {
                    publishResponse(message, participant.playerId.value, GroupLobbyResponse.FAILED, null)
                    return@forEach
                }
                if (!invite.preparing) {
                    invite.preparing = true
                    closeLobbyDialog(player, message.lobbyId)
                    if (localServer != message.hostServer) player.sendMessage(locales.notice(player, "multiplayer.preparing"))
                }
            }
            if (!player.hasPermission(USE_PERMISSION)) {
                publishResponse(message, player.uniqueId, GroupLobbyResponse.FAILED, null)
                abortPreparation(message, player, "multiplayer.invite-unavailable", recover = false)
                return@forEach
            }
            if (!playerDataReady(player)) {
                if (preparationRetryScheduled.add(key)) {
                    tasks.runLater(NETWORK_START_POLL_TICKS) {
                        preparationRetryScheduled.remove(key)
                        if (clock.millis() < message.expiresAtEpochMillis) receivePreparation(message)
                    }
                }
                return@forEach
            }
            if (duelSessions.isDisposablePlayerStateMode && localServer != message.arenaServer) {
                DuelLog.warn(
                    "multiplayer-disposable-origin-unsupported",
                    MatchId(message.lobbyId),
                    player,
                    "origin_server={} arena_server={} no durable origin escrow was captured",
                    localServer.value,
                    message.arenaServer.value,
                )
                publishResponse(message, player.uniqueId, GroupLobbyResponse.FAILED, null)
                return@forEach
            }
            if (!preparationInFlight.add(key)) return@forEach
            val originStatePreparation =
                if (duelSessions.isDisposablePlayerStateMode) {
                    // A participant already on the disposable arena host needs only transient
                    // identity/return routing; capture no inventory, health, or XP state.
                    CompletableFuture.completedFuture(Unit)
                } else {
                    duelSessions.storeOriginSnapshot(MatchId(message.lobbyId), player, inventoryReplaced = true)
                        .thenApply { Unit }
                }
            originStatePreparation
                .whenCompleteSync(tasks) { _, failure ->
                    preparationInFlight.remove(key)
                    if (failure != null) {
                        DuelLog.warn(
                            "multiplayer-origin-snapshot-failed",
                            MatchId(message.lobbyId),
                            player,
                            "error_type={} error={}",
                            failure.javaClass.simpleName,
                            failure.message,
                        )
                        publishResponse(message, player.uniqueId, GroupLobbyResponse.FAILED, null)
                        return@whenCompleteSync
                    }
                    if (!preparationStillCurrent(message, player)) {
                        recoverLatePreparation(message, player)
                        return@whenCompleteSync
                    }
                    if (!player.hasPermission(USE_PERMISSION)) {
                        publishResponse(message, player.uniqueId, GroupLobbyResponse.FAILED, null)
                        abortPreparation(message, player, "multiplayer.invite-unavailable")
                        return@whenCompleteSync
                    }
                    val readyPublished = publish(
                        message.copy(
                            messageId = "${message.lobbyId}:ready:${player.uniqueId}:${localServer.value}",
                            sourceServer = localServer,
                            type = GroupLobbyMessageType.READY,
                            targetId = PlayerId(player.uniqueId),
                        ),
                    )
                    if (!readyPublished) {
                        abortPreparation(message, player)
                        return@whenCompleteSync
                    }
                    if (!preparationStillCurrent(message, player)) {
                        recoverLatePreparation(message, player)
                        return@whenCompleteSync
                    }
                    remoteInvites[player.uniqueId]?.ready = true
                    if (localServer != message.arenaServer) {
                        val transferResult = transfer?.connect(player, message.arenaServer)
                        if (transferResult != BackendTransferResult.SENT) {
                            DuelLog.warn(
                                "multiplayer-transfer-failed",
                                MatchId(message.lobbyId),
                                player,
                                "result={}",
                                transferResult?.name ?: "UNAVAILABLE",
                            )
                            publishResponse(message, player.uniqueId, GroupLobbyResponse.FAILED, null)
                            abortPreparation(message, player)
                        }
                    }
                }
        }
    }

    private fun receiveReady(message: CrossServerGroupMessage) {
        if (message.hostServer != localServer) return
        val lobby = lobbies[message.lobbyId] ?: return
        if (expireLocalLobbyIfNeeded(lobby)) return
        if (lobby.phase != LobbyPhase.PREPARING || !sameLobby(lobby, message)) return
        lobby.ready += requireNotNull(message.targetId).value
        DuelLog.debug(
            "multiplayer-participant-ready",
            MatchId(lobby.id),
            "ready={}/{}",
            lobby.ready.size,
            lobby.participantIds.size,
        )
    }

    private fun receiveCancellation(message: CrossServerGroupMessage) {
        if (message.sourceServer == localServer) return
        lobbies[message.lobbyId]
            ?.takeIf { lobby -> sameLobby(lobby, message) }
            ?.let { cancelLobby(it, "multiplayer.cancelled", publishNetwork = false) }
        val affected = remoteInvites.filterValues { invite -> sameLobby(invite.message, message) }
        affected.forEach { (playerId, invite) ->
            remoteInvites.remove(playerId, invite)
            plugin.server.getPlayer(playerId)?.let { player ->
                closeLobbyDialog(player, message.lobbyId)
                player.sendMessage(locales.notice(player, "multiplayer.cancelled"))
                if (invite.preparing && !duelSessions.requestRecovery(player)) duelSessions.handleJoin(player)
            }
        }
    }

    private fun groupMessage(
        lobby: Lobby,
        type: GroupLobbyMessageType,
        targetId: PlayerId? = null,
    ): CrossServerGroupMessage =
        CrossServerGroupMessage(
            messageId = "${lobby.id}:${type.name.lowercase()}:${targetId?.value ?: localServer.value}",
            sourceServer = localServer,
            type = type,
            lobbyId = lobby.id,
            hostId = lobby.host.playerId,
            hostServer = localServer,
            arenaServer = lobby.arenaServer,
            objective = lobby.objective,
            participantKits = if (type == GroupLobbyMessageType.PREPARE) lobby.acceptedKits.mapKeys { PlayerId(it.key) } else emptyMap(),
            participants = lobby.participants,
            layout = lobby.layout,
            kitPolicy = lobby.kitPolicy,
            sharedKitId = lobby.sharedKit,
            expiresAtEpochMillis = lobby.expiresAtEpochMillis,
            targetId = targetId,
        )

    private fun publishResponse(
        source: CrossServerGroupMessage,
        playerId: UUID,
        response: GroupLobbyResponse,
        kitId: KitId?,
    ): Boolean =
        publish(
            source.copy(
                messageId = "${source.lobbyId}:response:${playerId}:${response.name.lowercase()}",
                sourceServer = localServer,
                type = GroupLobbyMessageType.RESPONSE,
                targetId = PlayerId(playerId),
                response = response,
                kitId = kitId,
            ),
        )

    private fun abortPreparation(
        message: CrossServerGroupMessage,
        player: Player,
        messageKey: String = "multiplayer.network-unavailable",
        recover: Boolean = true,
    ) {
        if (localServer == message.hostServer) {
            lobbies[message.lobbyId]
                ?.takeIf { lobby -> sameLobby(lobby, message) }
                ?.let { lobby -> cancelLobby(lobby, messageKey) }
            return
        }
        val invite = remoteInvites[player.uniqueId]
            ?.takeIf { candidate -> sameLobby(candidate.message, message) }
            ?: return
        if (!remoteInvites.remove(player.uniqueId, invite)) return
        closeLobbyDialog(player, message.lobbyId)
        player.sendMessage(locales.notice(player, messageKey))
        if (recover && !duelSessions.requestRecovery(player)) duelSessions.handleJoin(player)
    }

    private fun preparationStillCurrent(
        message: CrossServerGroupMessage,
        player: Player,
    ): Boolean {
        val now = clock.millis()
        if (!player.isOnline || now >= message.expiresAtEpochMillis || !message.hasAcceptableFutureDeadline(now)) return false
        return if (localServer == message.hostServer) {
            lobbies[message.lobbyId]
                ?.takeIf { lobby -> lobby.phase == LobbyPhase.PREPARING }
                ?.let { lobby -> sameLobby(lobby, message) } == true
        } else {
            remoteInvites[player.uniqueId]
                ?.takeIf { invite -> invite.accepted && invite.preparing }
                ?.let { invite -> sameLobby(invite.message, message) } == true
        }
    }

    private fun recoverLatePreparation(
        message: CrossServerGroupMessage,
        player: Player,
    ) {
        if (!player.isOnline) return
        if (clock.millis() >= message.expiresAtEpochMillis) {
            if (localServer == message.hostServer) {
                val lobby =
                    lobbies[message.lobbyId]
                        ?.takeIf { candidate -> candidate.phase == LobbyPhase.PREPARING && sameLobby(candidate, message) }
                if (lobby != null) {
                    cancelLobby(lobby, "multiplayer.expired")
                    return
                }
            } else {
                val invite =
                    remoteInvites[player.uniqueId]
                        ?.takeIf { candidate -> sameLobby(candidate.message, message) }
                if (invite != null && expireRemoteInviteIfNeeded(player, invite)) return
            }
        }
        if (!duelSessions.requestRecovery(player)) duelSessions.handleJoin(player)
    }

    private fun publish(message: CrossServerGroupMessage): Boolean =
        runCatching {
            requireNotNull(groupBus).publish(message)
            true
        }.getOrElse { failure ->
            plugin.logger.warning("Could not publish ArcDuels group message ${message.messageId}: ${failure.message}")
            false
        }

    private fun sameLobby(lobby: Lobby, message: CrossServerGroupMessage): Boolean =
        lobby.id == message.lobbyId &&
            lobby.host.playerId == message.hostId &&
            lobby.host.originServer == message.hostServer &&
            lobby.arenaServer == message.arenaServer &&
            lobby.objective == message.objective &&
            lobby.participants == message.participants &&
            lobby.layout == message.layout &&
            lobby.kitPolicy == message.kitPolicy &&
            lobby.sharedKit == message.sharedKitId &&
            lobby.expiresAtEpochMillis == message.expiresAtEpochMillis

    private fun sameLobby(offer: CrossServerGroupMessage, message: CrossServerGroupMessage): Boolean =
        offer.lobbyId == message.lobbyId &&
            offer.hostId == message.hostId &&
            offer.hostServer == message.hostServer &&
            offer.arenaServer == message.arenaServer &&
            offer.objective == message.objective &&
            offer.participants == message.participants &&
            offer.layout == message.layout &&
            offer.kitPolicy == message.kitPolicy &&
            offer.sharedKitId == message.sharedKitId &&
            offer.expiresAtEpochMillis == message.expiresAtEpochMillis

    private fun removeLobby(lobby: Lobby) {
        lobbies.remove(lobby.id, lobby)
        preparationInFlight.removeIf { (lobbyId, _) -> lobbyId == lobby.id }
        preparationRetryScheduled.removeIf { (lobbyId, _) -> lobbyId == lobby.id }
        lobby.participantIds.forEach { playerId ->
            lobbyByPlayer.remove(playerId, lobby.id)
            provisionalKits.remove(playerId)
        }
    }

    private fun closeLobbyDialog(player: Player, lobbyId: UUID) {
        if (!shownLobbies.remove(player.uniqueId, lobbyId)) return
        if (dialogs.ownsCurrentVisit(player)) dialogs.close(player)
    }

    private fun expireLocalLobbyIfNeeded(lobby: Lobby): Boolean {
        if (clock.millis() < lobby.expiresAtEpochMillis) return false
        if (lobbies[lobby.id] === lobby) cancelLobby(lobby, "multiplayer.expired")
        return true
    }

    /** Scheduler callbacks are cleanup hints; wall time remains the expiry authority. */
    private fun scheduleLocalLobbyExpiry(lobby: Lobby) {
        val remainingTicks =
            millisToTicksCeil(lobby.expiresAtEpochMillis - clock.millis())
                .coerceIn(1L, MAX_INVITE_TIMEOUT_TICKS)
        tasks.runLater(remainingTicks) {
            if (lobbies[lobby.id] !== lobby) return@runLater
            if (!expireLocalLobbyIfNeeded(lobby)) scheduleLocalLobbyExpiry(lobby)
        }
    }

    private fun expireRemoteInviteIfNeeded(player: Player, invite: RemoteInvite): Boolean {
        if (clock.millis() < invite.message.expiresAtEpochMillis) return false
        if (remoteInvites.remove(player.uniqueId, invite)) {
            publishResponse(invite.message, player.uniqueId, GroupLobbyResponse.FAILED, null)
            closeLobbyDialog(player, invite.message.lobbyId)
            player.sendMessage(locales.notice(player, "multiplayer.expired"))
            if (invite.preparing && !duelSessions.requestRecovery(player)) duelSessions.handleJoin(player)
        }
        return true
    }

    private fun scheduleRemoteInviteExpiry(
        player: Player,
        invite: RemoteInvite,
        delayTicks: Long = millisToTicksCeil(invite.message.expiresAtEpochMillis - clock.millis()),
    ) {
        tasks.runLater(delayTicks.coerceIn(1L, MAX_INVITE_TIMEOUT_TICKS)) {
            if (remoteInvites[player.uniqueId] !== invite) return@runLater
            if (!expireRemoteInviteIfNeeded(player, invite)) scheduleRemoteInviteExpiry(player, invite)
        }
    }

    private fun busy(player: Player): Boolean =
        duelSessions.isEngaged(player) || duelSessions.isStateLocked(player) || sessions.isEngaged(player)

    override fun close() {
        networkSubscription?.close()
        (drafts.keys + shownLobbies.keys).mapNotNull(plugin.server::getPlayer)
            .filter(dialogs::ownsCurrentVisit).forEach(dialogs::close)
        drafts.clear()
        shownLobbies.clear()
        remoteInvites.clear()
        lobbies.clear()
        lobbyByPlayer.clear()
        provisionalKits.clear()
        preparationInFlight.clear()
        preparationRetryScheduled.clear()
    }

    private fun layoutKey(layout: MultiplayerLayout): String = "multiplayer.layout.${layout.name.lowercase()}"

    private fun DuelObjectiveType.controlledKit(): KitId? = when (this) {
        DuelObjectiveType.SUMO -> KitId("sumo")
        DuelObjectiveType.BOXING, DuelObjectiveType.COMBO -> KitId("boxing")
        else -> null
    }

    private companion object {
        val SELECTED: TextColor = TextColor.color(0x9bd48d)
        val SELF: TextColor = TextColor.color(0x85dfc4)
        const val PLAYERS_PER_PAGE = 8
        const val KITS_PER_PAGE = 12
        const val ROSTER_PER_PAGE = 6
        const val INVITE_TIMEOUT_TICKS = 900L
        const val MAX_INVITE_TIMEOUT_TICKS = 12_000L
        const val NETWORK_START_POLL_TICKS = 1L
    }
}

private fun millisToTicksCeil(millis: Long): Long =
    (millis.coerceAtLeast(1L) + MILLIS_PER_TICK - 1L) / MILLIS_PER_TICK

private const val MILLIS_PER_TICK = 50L
