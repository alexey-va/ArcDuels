package ru.ruscrafting.duels.paper

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import net.kyori.adventure.text.Component
import org.bukkit.Material
import org.bukkit.block.BlockState
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerTeleportEvent
import org.bukkit.inventory.ItemStack
import org.mockbukkit.mockbukkit.entity.PlayerMock
import ru.arc.core.BudgetedTaskQueue
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.TestTaskScheduler
import ru.arc.paper.audience.PaperAudienceEffects
import ru.arc.paper.playerstate.PaperPlayerDataPersistence
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation
import ru.ruscrafting.duels.domain.ChallengeStatus
import ru.ruscrafting.duels.domain.DuelChallenge
import ru.ruscrafting.duels.domain.DuelMode
import ru.ruscrafting.duels.domain.DuelRules
import ru.ruscrafting.duels.domain.InMemoryStatisticsRepository
import ru.ruscrafting.duels.domain.KitId
import ru.ruscrafting.duels.domain.MatchCoordinator
import ru.ruscrafting.duels.domain.MatchId
import ru.ruscrafting.duels.domain.MatchState
import ru.ruscrafting.duels.domain.MultiplayerMatchOutcome
import ru.ruscrafting.duels.domain.MultiplayerMatchRepository
import ru.ruscrafting.duels.domain.PlayerId
import ru.ruscrafting.duels.domain.PlayerStateEscrow
import ru.ruscrafting.duels.domain.PlayerStateEscrowRepository
import ru.ruscrafting.duels.domain.ServerId
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture

class SessionFailureRecoveryTest : StringSpec({
    "group combat escrow is unavailable to both the player and administrator recovery actions" {
        withSessionHarness {
            val duel = duelManager()
            duel.attachExternalEngagement(manager::isEngaged)
            try {
                startAndArrive(ffaRoster(players))
                val player = players.first()
                manager.activeCount() shouldBe 1
                val kit = player.inventory.getItem(0)?.clone()
                playerStates.isPending(player.uniqueId) shouldBe true
                duel.hasPendingRecovery(player) shouldBe false
                duel.requestRecovery(player) shouldBe false
                duel.adminRecover(player).join().status shouldBe AdminRecoveryStatus.BUSY
                paper.performTicks(8)
                player.inventory.getItem(0) shouldBe kit
                playerStates.isPending(player.uniqueId) shouldBe true
                duel.isPreparing(player) shouldBe false
            } finally {
                duel.shutdown()
            }
        }
    }

    "pending and administrator restores recheck group ownership after native decode" {
        withSessionHarness {
            val repository = InMemoryEscrowRepository()
            val writer = DurablePlayerStateService(plugin, host, repository)
            val (pending, retained) = players
            writer.store(MatchId.random(), pending, inventoryReplaced = true).join()
            writer.retain(writer.store(MatchId.random(), retained, inventoryReplaced = true).join()).join()
            pending.inventory.setItem(0, ItemStack(Material.DIRT))
            retained.inventory.setItem(1, ItemStack(Material.DIRT))
            val scheduler = TestTaskScheduler()
            LifecycleTaskScope(scheduler).use { scope ->
                BudgetedTaskQueue(scope).use { queue ->
                    val service = DurablePlayerStateService(plugin, host, repository, nativeWork = queue)
                    service.discover(pending.uniqueId).join()
                    val duel = duelManager(service)
                    var engaged = false
                    duel.attachExternalEngagement { engaged }
                    try {
                        duel.requestRecovery(pending) shouldBe true
                        val replay = duel.adminRecover(retained)
                        paper.performTicks(3)
                        replay.isDone shouldBe false
                        engaged = true
                        val combat = writer.store(MatchId.random(), retained, inventoryReplaced = true).join()
                        service.discover(retained.uniqueId).join() shouldBe combat.escrow
                        scheduler.tick(8)
                        paper.performTicks(5)
                        pending.inventory.getItem(0)?.type shouldBe Material.DIRT
                        retained.inventory.getItem(1)?.type shouldBe Material.DIRT
                        service.isPending(pending.uniqueId) shouldBe true
                        replay.isDone shouldBe true
                        replay.join().status shouldBe AdminRecoveryStatus.BUSY
                        duel.isPreparing(retained) shouldBe false
                        service.pending(retained.uniqueId) shouldBe combat.escrow
                        service.retain(combat).join()
                        engaged = false
                        duel.isStateLocked(retained) shouldBe false
                        paper.performTicks(15)
                        scheduler.tick(8)
                        paper.performTicks(3)
                        pending.inventory.getItem(0)?.type shouldBe Material.GOLDEN_APPLE
                        service.isPending(pending.uniqueId) shouldBe false
                        duel.isStateLocked(pending) shouldBe false
                    } finally {
                        duel.shutdown()
                    }
                }
            }
        }
    }

    "network cancellation notifies return handlers only after releasing both participants and the arena" {
        withSessionHarness {
            val scheduler = TestTaskScheduler()
            LifecycleTaskScope(scheduler).use { scope ->
                BudgetedTaskQueue(scope).use { queue ->
                    val repository = InMemoryEscrowRepository()
                    val challenge = challenge()
                    val id = MatchId(challenge.id.value)
                    DurablePlayerStateService(plugin, host, repository).store(id, players[0], inventoryReplaced = true).join()
                    DurablePlayerStateService(plugin, origin, repository).store(id, players[1], inventoryReplaced = true).join()
                    val manager = duelManager(DurablePlayerStateService(plugin, host, repository, nativeWork = queue))
                    try {
                        val start = manager.startNetwork(challenge, mapOf(challenge.challenger to host, challenge.target to origin))
                        var engaged: List<Boolean>? = null
                        var reserved = -1
                        var recovered = false
                        start.whenComplete { _, failure ->
                            if (failure != null) {
                                engaged = players.take(2).map(manager::isEngaged)
                                reserved = arenas.reservedCount()
                                recovered = manager.requestRecovery(players[0])
                            }
                        }
                        manager.handleForfeit(players[1]) shouldBe true
                        start.isCancelled shouldBe true
                        engaged shouldBe listOf(false, false)
                        reserved shouldBe 0
                        recovered shouldBe true
                        scheduler.tick(8)
                        paper.performTicks(3)
                        manager.matchFor(players[1]) shouldBe null
                    } finally {
                        manager.shutdown()
                    }
                }
            }
        }
    }

    "a player rejoining during the local finale is unlocked when the match releases" {
        withSessionHarness {
            val duel = duelManager(celebrationTicks = 20)
            try {
                duel.start(challenge()).join()
                paper.performTicks(2)
                val old = players.first()
                duel.handleQuit(old)
                playerStates.isPending(old.uniqueId) shouldBe false
                val current = reconnect(old)
                duel.handleJoin(current)
                duel.isStateLocked(current) shouldBe true
                paper.performTicks(25)
                duel.matchFor(current) shouldBe null
                duel.isPreparing(current) shouldBe false
                duel.isStateLocked(current) shouldBe false
                arenas.reservedCount() shouldBe 0
            } finally {
                duel.shutdown()
            }
        }
    }

    "a replacement connection waits for cancelled group escrow and player data before recovery" {
        val saved = InMemoryEscrowRepository()
        val gate = CompletableFuture<Unit>()
        val delayed = object : PlayerStateEscrowRepository by saved {
            override fun saveAll(snapshots: List<PlayerStateEscrow>): CompletableFuture<Unit> =
                gate.thenCompose { saved.saveAll(snapshots) }
        }
        withSessionHarness(delayed) {
            var ready = false
            val duel = duelManager(playerDataReady = { ready })
            duel.attachExternalEngagement(manager::isEngaged)
            try {
                val start = manager.start(ffaRoster(players), players.associateBy { PlayerId(it.uniqueId) })
                paper.performTicks(3)
                val old = players.first()
                manager.handleQuit(old)
                duel.handleQuit(old)
                val current = reconnect(old)
                current.inventory.setItem(0, ItemStack(Material.DIRT))
                duel.handleJoin(current)
                gate.complete(Unit)
                paper.performTicks(15)
                start.isCompletedExceptionally shouldBe true
                manager.isEngaged(current) shouldBe false
                saved.pendingCount() shouldBe 1
                current.inventory.getItem(0)?.type shouldBe Material.DIRT
                duel.isStateLocked(current) shouldBe true
                ready = true
                paper.performTicks(15)
                current.inventory.getItem(0)?.type shouldBe Material.GOLDEN_APPLE
                saved.pendingCount() shouldBe 0
                saved.retainedCount() shouldBe players.size
                duel.isStateLocked(current) shouldBe false
                teleports.pendingCount shouldBe 0
            } finally {
                duel.shutdown()
            }
        }
    }

    "a missing origin rejects the network start even while its arena is busy" {
        withSessionHarness {
            val challenge = challenge()
            val occupied = arenas.reserve(challenge.rules).join()
            val manager = duelManager()
            try {
                val start = manager.startNetwork(challenge, challenge.origins())
                start.isCompletedExceptionally shouldBe true
                manager.queueSize() shouldBe 0
                manager.isEngaged(players.first()) shouldBe false
                arenas.reservedCount() shouldBe 1
            } finally {
                occupied.close()
                manager.shutdown()
            }
        }
    }

    "leaving during network decode releases the reservation and late binds never start combat" {
        withSessionHarness {
            val scheduler = TestTaskScheduler()
            LifecycleTaskScope(scheduler).use { scope ->
                BudgetedTaskQueue(scope).use { queue ->
                    val repository = InMemoryEscrowRepository()
                    val challenge = challenge()
                    storeOrigins(repository, challenge)
                    val service = DurablePlayerStateService(plugin, host, repository, nativeWork = queue)
                    val manager = duelManager(service)
                    try {
                        val start = manager.startNetwork(challenge, challenge.origins())
                        start.isDone shouldBe false
                        arenas.reservedCount() shouldBe 1
                        manager.handleForfeit(players.first()) shouldBe true
                        scheduler.tick(8)
                        paper.performTicks(5)
                        start.isCancelled shouldBe true
                        players.take(2).forEachIndexed { index, player ->
                            manager.isEngaged(player) shouldBe false
                            player.inventory.getItem(index)?.type shouldBe Material.GOLDEN_APPLE
                        }
                        arenas.reservedCount() shouldBe 0
                        repository.pendingCount() shouldBe 2
                    } finally {
                        manager.shutdown()
                    }
                }
            }
        }
    }

    "a refused second arena teleport restores both host baselines and keeps the origin escrows" {
        withSessionHarness {
            val repository = InMemoryEscrowRepository()
            val challenge = challenge()
            storeOrigins(repository, challenge)
            val saves = mutableListOf<Player>()
            val manager = duelManager(DurablePlayerStateService(plugin, host, repository), save = { player ->
                saves += player
                check(saves.size > 1) { "planned first host save failure" }
            })
            val origins = players.take(2).map { it.location.clone() }
            refuseArenaTeleport(players[1], origins[1].z)
            try {
                val starting = manager.startNetwork(challenge, challenge.origins())
                starting.isDone shouldBe false
                arenas.reservedCount() shouldBe 1
                players.take(2).all(manager::isEngaged) shouldBe true
                paper.performTicks(21)
                starting.isCompletedExceptionally shouldBe true
                saves shouldBe listOf(players[0], players[1], players[0])
                players.take(2).forEachIndexed { index, player ->
                    player.inventory.getItem(index)?.type shouldBe Material.GOLDEN_APPLE
                    player.location shouldBe origins[index]
                    manager.isEngaged(player) shouldBe false
                }
                arenas.reservedCount() shouldBe 0
                repository.pendingCount() shouldBe 2
            } finally {
                manager.shutdown()
            }
        }
    }

    "a refused teleport between rounds cancels the series and restores both players once" {
        withSessionHarness {
            val saves = mutableListOf<Player>()
            val manager = duelManager(save = { saves += it })
            val origins = players.take(2).map { it.location.clone() }
            try {
                manager.start(challenge(bestOf = 3)).join()
                paper.performTicks(2)
                refuseArenaTeleport(players[1], origins[1].z)
                var cancellations = 0
                manager.onCancelled { cancellations++ }
                manager.handleElimination(players[1])
                manager.matchFor(players[0])?.state shouldBe MatchState.COUNTDOWN
                paper.performTicks(40)
                cancellations shouldBe 1
                arenas.reservedCount() shouldBe 0
                saves.size shouldBe 2
                players.take(2).forEachIndexed { index, player ->
                    manager.isEngaged(player) shouldBe false
                    player.inventory.getItem(index)?.type shouldBe Material.GOLDEN_APPLE
                    player.location shouldBe origins[index]
                }
            } finally {
                manager.shutdown()
            }
        }
    }

    "async arena cleanup completes before terminal callbacks inspect the match" {
        withSessionHarness {
            val cleanup = CompletableFuture<Unit>()
            val manager = duelManager(rollback = rollback { cleanup })
            try {
                manager.start(challenge()).join()
                paper.performTicks(2)
                var completed = 0
                manager.onCompleted { completed++ }
                manager.handleElimination(players[1])
                arenas.reservedCount() shouldBe 1
                completed shouldBe 0
                cleanup.complete(Unit)
                paper.performTicks(2)
                completed shouldBe 1
                arenas.reservedCount() shouldBe 0
                players[0].inventory.getItem(0)?.type shouldBe Material.GOLDEN_APPLE
            } finally {
                manager.shutdown()
            }
        }
    }

    "a failed arena cleanup retries the rollback without resubmitting a persisted result" {
        withSessionHarness {
            var attempts = 0
            val manager = duelManager(rollback = rollback {
                if (++attempts == 1) CompletableFuture.failedFuture(IllegalStateException("planned rollback failure"))
                else CompletableFuture.completedFuture(Unit)
            })
            try {
                manager.start(challenge()).join()
                paper.performTicks(2)
                var completed = 0
                manager.onCompleted { completed++ }
                manager.handleElimination(players[1])
                manager.matchFor(players[0])?.state shouldBe MatchState.COMPLETED
                arenas.reservedCount() shouldBe 1
                paper.performTicks(65)
                attempts shouldBe 2
                completed shouldBe 1
                arenas.reservedCount() shouldBe 0
            } finally {
                manager.shutdown()
            }
        }
    }

    "a stale empty lookup cannot unlock a later durable snapshot" {
        withSessionHarness {
            val delayed = CompletableFuture<PlayerStateEscrow?>()
            val repository = object : PlayerStateEscrowRepository by InMemoryEscrowRepository() {
                override fun findPending(playerId: PlayerId) = delayed
            }
            val service = DurablePlayerStateService(plugin, host, repository)
            val player = players.first()
            val discovery = service.discover(player.uniqueId)
            val stored = service.store(MatchId.random(), player, inventoryReplaced = true).join()
            delayed.complete(null)
            discovery.join() shouldBe stored.escrow
            service.pending(player.uniqueId) shouldBe stored.escrow
        }
    }

    "a lookup started before archival cannot bring the retained escrow back into active recovery" {
        withSessionHarness {
            val delayed = CompletableFuture<PlayerStateEscrow?>()
            val repository = object : PlayerStateEscrowRepository by InMemoryEscrowRepository() {
                override fun findPending(playerId: PlayerId) = delayed
            }
            val service = DurablePlayerStateService(plugin, host, repository)
            val player = players.first()
            val stored = service.store(MatchId.random(), player, inventoryReplaced = true).join()
            val discovery = service.discover(player.uniqueId)
            service.retain(stored).join()
            delayed.complete(stored.escrow)
            discovery.join() shouldBe null
            service.isPending(player.uniqueId) shouldBe false
        }
    }

    "one failed result message cannot leave a completed group locked or hide every other result" {
        withSessionHarness {
            val delivered = mutableListOf<Player>()
            val failing = object : PaperAudienceEffects by audience {
                override fun sendMessage(player: Player, message: Component) {
                    check(player !== players.first()) { "planned unavailable recipient" }
                    delivered += player
                }
            }
            MultiplayerSessionManager(
                host, arenas, kits, playerStates, results, locales, tasks, tickets,
                audience = failing, teleports = teleports, playerData = PaperPlayerDataPersistence {}, countdownSeconds = 0,
            ).use { group ->
                group.start(ffaRoster(players), players.associateBy { PlayerId(it.uniqueId) })
                paper.performTicks(4)
                teleports.completeAll()
                paper.performTicks(4)
                players.dropLast(1).forEach(group::eliminate)
                results.completion.complete(true)
                paper.performTicks(70)
                group.activeCount() shouldBe 0
                delivered.toSet() shouldBe players.drop(1).toSet()
                results.writes.size shouldBe 1
                players.forEachIndexed { index, player ->
                    group.isLocked(player) shouldBe false
                    player.inventory.getItem(index)?.type shouldBe Material.GOLDEN_APPLE
                }
            }
        }
    }

    "a cancelled local group start never equips anyone or keeps the reservation" {
        withSessionHarness {
            val start = manager.start(ffaRoster(players), players.associateBy { PlayerId(it.uniqueId) })
            start.cancel(false) shouldBe true
            paper.performTicks(8)
            teleports.pendingCount shouldBe 0
            manager.activeCount() shouldBe 0
            arenas.reservedCount() shouldBe 0
            players.forEachIndexed { index, player ->
                manager.isLocked(player) shouldBe false
                player.inventory.getItem(index)?.type shouldBe Material.GOLDEN_APPLE
            }
        }
    }

    "a forfeit during group escrow keeps players locked through commit and cancels all kit changes" {
        val saved = InMemoryEscrowRepository()
        val gate = CompletableFuture<Unit>()
        val started = CompletableFuture<Unit>()
        val delayed = object : PlayerStateEscrowRepository by saved {
            override fun saveAll(snapshots: List<PlayerStateEscrow>): CompletableFuture<Unit> {
                started.complete(Unit)
                return gate.thenCompose { saved.saveAll(snapshots) }
            }
        }
        withSessionHarness(delayed) {
            val start = manager.start(ffaRoster(players), players.associateBy { PlayerId(it.uniqueId) })
            paper.performTicks(3)
            started.isDone shouldBe true
            manager.handleForfeit(players.first()) shouldBe true
            players.all(manager::isLocked) shouldBe true
            arenas.reservedCount() shouldBe 1
            start.isDone shouldBe false
            gate.complete(Unit)
            paper.performTicks(8)
            start.isCompletedExceptionally shouldBe true
            teleports.pendingCount shouldBe 0
            arenas.reservedCount() shouldBe 0
            saved.pendingCount() shouldBe 0
            saved.retainedCount() shouldBe players.size
            players.forEachIndexed { index, player ->
                manager.isLocked(player) shouldBe false
                player.inventory.getItem(index)?.type shouldBe Material.GOLDEN_APPLE
            }
            startAndArrive(ffaRoster(players))
            manager.activeCount() shouldBe 1
        }
    }

    "closing a group during admission releases its arena without waiting for another tick" {
        withSessionHarness {
            val start = manager.start(ffaRoster(players), players.associateBy { PlayerId(it.uniqueId) })
            arenas.reservedCount() shouldBe 1
            manager.close()
            start.isCancelled shouldBe true
            arenas.reservedCount() shouldBe 0
            paper.performTicks(6)
            teleports.pendingCount shouldBe 0
            manager.activeCount() shouldBe 0
        }
    }

    "a group return never transfers a participant who already left the session" {
        val saved = InMemoryEscrowRepository()
        val returned = mutableListOf<Player>()
        withSessionHarness(saved, networkReturn = { player, _ -> returned += player }) {
            val id = MatchId.random()
            val roster = ffaRoster(players)
            DurablePlayerStateService(plugin, origin, saved).storeAll(id, players, inventoryReplaced = true).join()
            manager.startNetwork(id, roster, players.associateBy { PlayerId(it.uniqueId) }, roster.playerIds.associateWith { origin })
            paper.performTicks(4)
            teleports.completeAll()
            paper.performTicks(4)
            manager.handleQuit(players.first())
            manager.isEngaged(players.first()) shouldBe false
            players.drop(1).dropLast(1).forEach(manager::eliminate)
            results.completion.complete(true)
            paper.performTicks(70)
            manager.activeCount() shouldBe 0
            returned.toSet() shouldBe players.drop(1).toSet()
            saved.pendingCount() shouldBe players.size
        }
    }

    "a synchronous storage rejection retries the same group outcome before restoring players" {
        withSessionHarness {
            val attempts = mutableListOf<MultiplayerMatchOutcome>()
            val repository = object : MultiplayerMatchRepository {
                override fun record(outcome: MultiplayerMatchOutcome): CompletableFuture<Boolean> {
                    attempts += outcome
                    check(attempts.size != 1) { "planned submission rejection" }
                    return CompletableFuture.completedFuture(true)
                }
            }
            MultiplayerSessionManager(
                host, arenas, kits, playerStates, repository, locales, tasks, tickets,
                audience = audience, teleports = teleports, playerData = PaperPlayerDataPersistence {}, countdownSeconds = 0,
            ).use { group ->
                group.start(ffaRoster(players), players.associateBy { PlayerId(it.uniqueId) })
                paper.performTicks(4)
                teleports.completeAll()
                paper.performTicks(4)
                players.dropLast(1).forEach(group::eliminate)
                paper.performTicks(30)
                attempts.size shouldBe 1
                players.all(group::isLocked) shouldBe true
                paper.performTicks(80)
                attempts.size shouldBe 2
                attempts.distinct().size shouldBe 1
                group.activeCount() shouldBe 0
                arenas.reservedCount() shouldBe 0
            }
        }
    }
})

private val host = ServerId("group-test")
private val origin = ServerId("other-origin")

private fun MultiplayerHarness.reconnect(old: PlayerMock): PlayerMock {
    old.disconnect() shouldBe true
    val current = PlayerMock(paper.server, old.name, old.uniqueId)
    paper.server.addPlayer(current)
    (paper.server.getPlayer(old.uniqueId) === current) shouldBe true
    return current
}

private fun withSessionHarness(
    repository: PlayerStateEscrowRepository = InMemoryEscrowRepository(),
    networkReturn: (Player, ServerId) -> Unit = { _, _ -> },
    block: MultiplayerHarness.() -> Unit,
) {
    MockBukkitTestRuntime.open().use { paper ->
        failOnUnsupportedMockBukkitOperation {
            multiplayerHarness(paper, escrowRepository = repository, networkReturn = networkReturn).use(block)
        }
    }
}

private fun MultiplayerHarness.refuseArenaTeleport(target: Player, originZ: Double) {
    val listener = object : Listener {
        @EventHandler
        fun onTeleport(event: PlayerTeleportEvent) {
            if (event.player === target && event.to.z != originZ) event.isCancelled = true
        }
    }
    plugin.server.pluginManager.registerEvents(listener, plugin)
}

private fun MultiplayerHarness.challenge(bestOf: Int = 1): DuelChallenge {
    val now = Instant.now()
    return DuelChallenge.create(
        PlayerId(players[0].uniqueId), PlayerId(players[1].uniqueId),
        DuelRules(DuelMode.KIT, KitId("classic"), bestOf = bestOf), now, Duration.ofSeconds(60),
    ).resolve(ChallengeStatus.ACCEPTED, now)
}

private fun DuelChallenge.origins() = mapOf(challenger to origin, target to origin)

private fun MultiplayerHarness.storeOrigins(repository: InMemoryEscrowRepository, challenge: DuelChallenge) {
    DurablePlayerStateService(plugin, origin, repository)
        .storePair(MatchId(challenge.id.value), players[0], players[1], inventoryReplaced = true).join()
}

private fun MultiplayerHarness.duelManager(
    service: DurablePlayerStateService = playerStates,
    rollback: DuelBlockRollback? = null,
    save: (Player) -> Unit = {},
    celebrationTicks: Long = 0,
    playerDataReady: (Player) -> Boolean = { true },
) = DuelSessionManager(
    plugin, MatchCoordinator(host, arenas, InMemoryStatisticsRepository()), arenas, kits, service, locales,
    countdownSeconds = 0, teleportStabilizationTicks = 0, celebrationDurationTicks = celebrationTicks, playerDataSaver = save,
    playerDataReady = playerDataReady, recoveryApplyDelayTicks = 0,
    celebrationPlay = { _, _ -> }, blockRollback = rollback, defaultPostMatchReturnPolicy = PostMatchReturnPolicy.AUTOMATIC,
)

private fun rollback(cleanup: () -> CompletableFuture<Unit>): DuelBlockRollback = mockk {
    every { available } returns true
    every { restore(any(), any<MutableMap<Any, BlockState>>()) } answers { cleanup() }
}
