package ru.ruscrafting.duels.paper

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.bukkit.entity.Player
import ru.arc.paper.network.BackendTransferResult
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.redis.InMemoryRedis
import ru.arc.redis.ServerIdentity
import ru.ruscrafting.duels.domain.ArenaId
import ru.ruscrafting.duels.domain.ArenaSelection
import ru.ruscrafting.duels.domain.ChallengeId
import ru.ruscrafting.duels.domain.ChallengeRegistry
import ru.ruscrafting.duels.domain.ChallengeStatus
import ru.ruscrafting.duels.domain.DuelChallenge
import ru.ruscrafting.duels.domain.DuelMode
import ru.ruscrafting.duels.domain.DuelRules
import ru.ruscrafting.duels.domain.DuelWagerService
import ru.ruscrafting.duels.domain.InMemoryStatisticsRepository
import ru.ruscrafting.duels.domain.KitId
import ru.ruscrafting.duels.domain.MatchId
import ru.ruscrafting.duels.domain.PlayerId
import ru.ruscrafting.duels.domain.PlayerStatistics
import ru.ruscrafting.duels.domain.ServerId
import ru.ruscrafting.duels.domain.StatisticsRepository
import ru.ruscrafting.duels.domain.WagerPrepareResult
import ru.ruscrafting.duels.domain.WagerSettlementResult
import ru.ruscrafting.duels.redis.ChallengeMessageType
import ru.ruscrafting.duels.redis.CrossServerChallengeBus
import ru.ruscrafting.duels.redis.CrossServerChallengeMessage
import ru.ruscrafting.duels.redis.NetworkArenaDirectory
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CompletableFuture

class DuelChallengeLifecycleTest : StringSpec({
    "an unknown button id never accepts or denies the current invitation" {
        withChallenges {
            val current = invite()
            controller.accept(target, ChallengeId.random())
            controller.deny(target, ChallengeId.random())
            registry.find(current.id) shouldBe current
            controller.accept(target)
            paper.performTicks(1)
            verify(exactly = 1) { sessions.start(match { it.id == current.id }) }
        }
    }

    "a quit closes the correct side immediately and a later click cannot start it" {
        withChallenges {
            val outgoing = invite()
            controller.handleQuit(sender)
            registry.find(outgoing.id)?.status shouldBe ChallengeStatus.CANCELLED
            val incoming = invite()
            controller.handleQuit(target)
            registry.find(incoming.id)?.status shouldBe ChallengeStatus.DENIED
            controller.accept(target, incoming.id)
            registry.pendingCount shouldBe 0
            paper.performTicks(1)
            verify(exactly = 0) { sessions.start(any()) }
        }
    }

    "a quit between local acceptance and the first routing tick frees both players" {
        withChallenges {
            controller.accept(target, invite().id)
            controller.activeAcceptedMatchCount() shouldBe 1
            controller.handleQuit(sender)
            controller.activeAcceptedMatchCount() shouldBe 0
            paper.performTicks(1)
            verify(exactly = 0) { sessions.start(any()) }
            invite().status shouldBe ChallengeStatus.PENDING
        }
    }

    listOf(false, true).forEach { alreadyExpired ->
        "Spawn accepts a millisecond before expiry and Parkour still returns both guests on failure (expiry cached=$alreadyExpired)" {
            withChallenges(network = true) {
                val host = ServerId("parkour")
                val selection = ArenaSelection(host, ArenaId("kit1"))
                val fromSpawn = InMemoryRedis(ServerIdentity { local.value })
                val onParkour = InMemoryRedis(ServerIdentity { host.value })
                val hostRegistry = ChallengeRegistry(clock)
                val hostSessions = mockk<DuelSessionManager>(relaxed = true)
                val returnTransfer = mockk<PlayerTransfer>()
                every { returnTransfer.connect(any(), local) } returns BackendTransferResult.SENT
                every { hostSessions.startNetwork(any(), any(), any()) } returns
                    CompletableFuture.failedFuture(IllegalStateException("arena unavailable"))
                every { arenas.select(any(), any(), any(), any()) } returns host
                every { arenas.choices(any(), any()) } returns emptyList()
                every { transfer.connect(any(), host) } returns BackendTransferResult.SENT
                val firstSave = CompletableFuture<StoredPlayerSnapshot>()
                val secondSave = CompletableFuture<StoredPlayerSnapshot>()
                every { sessions.storeOriginSnapshot(any(), sender) } returns firstSave
                every { sessions.storeOriginSnapshot(any(), target) } returns secondSave

                CrossServerChallengeBus(fromSpawn, local, clock = clock).use { originBus ->
                    every { bus.publish(any()) } answers { originBus.publish(firstArg()) }
                    controller.challenge(sender, targets.local(target), DuelRules(DuelMode.KIT, KitId("classic")), selection)
                    val offer = registry.pendingFor(PlayerId(sender.uniqueId)).single()
                    now = offer.expiresAt.minusMillis(1)
                    controller.accept(target, offer.id)
                    val payload = fromSpawn.getPublishedMessages().single().message
                    now = offer.expiresAt
                    paper.performTicks(1)
                    firstSave.complete(mockk())
                    secondSave.complete(mockk())
                    paper.performTicks(1)
                    verify(exactly = 1) { transfer.connect(sender, host) }
                    verify(exactly = 1) { transfer.connect(target, host) }
                    listOf(sender, target).forEach {
                        controller.handleQuit(it)
                        it.disconnect()
                    }
                    paper.performTicks(1)
                    controller.activeAcceptedMatchCount() shouldBe 0

                    if (alreadyExpired) hostRegistry.register(offer).status shouldBe ChallengeStatus.EXPIRED
                    CrossServerChallengeBus(onParkour, host, clock = clock).use { hostBus ->
                        DuelController(
                            plugin, hostRegistry, hostSessions, InMemoryStatisticsRepository(), LocaleService.load(plugin),
                            DuelTargetDirectory(plugin, host, null), host, challengeBus = hostBus, arenaDirectory = arenas,
                            transfer = returnTransfer, clock = clock, playerStateMode = PlayerStateMode.DISPOSABLE,
                            kitFingerprint = { fingerprint },
                        ).use { destination ->
                            onParkour.simulateExternalMessage(CrossServerChallengeBus.CHANNEL, payload, local.value)
                            destination.activeAcceptedMatchCount() shouldBe 1
                            sender.reconnect()
                            target.reconnect()
                            paper.performTicks(2)
                            onParkour.simulateExternalMessage(CrossServerChallengeBus.CHANNEL, payload, local.value)
                            paper.performTicks(1)
                            verify(exactly = 1) { hostSessions.startNetwork(match { it.id == offer.id }, any(), null) }
                            verify(exactly = 1) { returnTransfer.connect(sender, local) }
                            verify(exactly = 1) { returnTransfer.connect(target, local) }
                            destination.activeAcceptedMatchCount() shouldBe 0
                        }
                    }
                }
            }
        }
    }

    "a target clock preceding creation leaves the offer available for a timely retry" {
        withChallenges(network = true) {
            val offer = remoteOffer()
            now = offer.challenge.createdAt.minusMillis(2)
            receive(offer)
            controller.accept(target, offer.challenge.id)
            registry.find(offer.challenge.id)?.status shouldBe ChallengeStatus.PENDING
            verify(exactly = 0) { bus.publish(any()) }
            now = offer.challenge.createdAt
            controller.accept(target, offer.challenge.id)
            registry.find(offer.challenge.id)?.status shouldBe ChallengeStatus.ACCEPTED
            verify(exactly = 1) { bus.publish(any()) }
        }
    }

    "a valid decision can arrive just before creation on the arena clock but never far in the future" {
        withChallenges(network = true) {
            val offer = remoteOffer()
            val accepted = offer.copy(
                type = ChallengeMessageType.RESOLUTION,
                targetCurrentServer = remote,
                challenge = offer.challenge.copy(status = ChallengeStatus.ACCEPTED),
                matchServer = local,
                messageId = NetworkAcceptanceId.encode(offer.challenge.id, remote, offer.challenge.createdAt),
            )
            now = offer.challenge.createdAt.minusSeconds(6)
            receive(accepted)
            registry.find(offer.challenge.id) shouldBe null
            now = offer.challenge.createdAt.minusMillis(2)
            receive(accepted)
            registry.find(offer.challenge.id)?.status shouldBe ChallengeStatus.ACCEPTED
            verify(exactly = 1) { sessions.expectNetworkMatch(any()) }
        }
    }

    "a late acceptance on a third-party arena host never reserves players or starts a match" {
        withChallenges(network = true) {
            val offer = remoteOffer()
            now = offer.challenge.expiresAt
            receive(offer.copy(
                type = ChallengeMessageType.RESOLUTION,
                sourceServer = remote,
                targetCurrentServer = remote,
                challenge = offer.challenge.copy(status = ChallengeStatus.ACCEPTED),
                matchServer = local,
            ))
            controller.activeAcceptedMatchCount() shouldBe 0
            verify(exactly = 0) { sessions.expectNetworkMatch(any()) }
        }
    }

    "a timed acceptance is bound to the exact sender and challenge and cannot extend the transfer timeout" {
        withChallenges(network = true) {
            val offer = remoteOffer()
            val acceptedAt = offer.challenge.expiresAt.minusNanos(1)
            val accepted = offer.copy(
                type = ChallengeMessageType.RESOLUTION,
                sourceServer = remote,
                targetCurrentServer = remote,
                challenge = offer.challenge.copy(status = ChallengeStatus.ACCEPTED),
                matchServer = local,
                messageId = NetworkAcceptanceId.encode(offer.challenge.id, remote, acceptedAt),
            )
            now = offer.challenge.expiresAt
            NetworkAcceptanceId.read(accepted, now) shouldBe acceptedAt
            val earlyReceipt = acceptedAt.minusMillis(2)
            NetworkAcceptanceId.read(accepted, earlyReceipt) shouldBe earlyReceipt
            val invalidTime = NetworkAcceptanceId.encode(offer.challenge.id, remote, offer.challenge.expiresAt)
            NetworkAcceptanceId.read(accepted.copy(messageId = invalidTime), earlyReceipt) shouldBe null
            NetworkAcceptanceId.read(accepted.copy(messageId = accepted.messageId + "Z"), now) shouldBe null
            NetworkAcceptanceId.read(accepted.copy(challenge = accepted.challenge.copy(id = ChallengeId.random())), now) shouldBe null
            NetworkAcceptanceId.read(accepted.copy(sourceServer = local, targetCurrentServer = local), now) shouldBe null
            now = acceptedAt.plusSeconds(30)
            receive(accepted)
            verify(exactly = 0) { sessions.expectNetworkMatch(any()) }
            verify(exactly = 0) { transfer.connect(any(), any()) }
            controller.activeAcceptedMatchCount() shouldBe 0
        }
    }

    "a repeated resolution cannot restart a completed routing attempt" {
        withChallenges(network = true) {
            val offer = remoteOffer()
            val accepted = offer.copy(
                type = ChallengeMessageType.RESOLUTION,
                sourceServer = local,
                challenge = offer.challenge.copy(status = ChallengeStatus.ACCEPTED, challenger = PlayerId(sender.uniqueId)),
                matchServer = local,
                challengerServer = remote,
                targetServer = remote,
            )
            every { sessions.startNetwork(any(), any(), any()) } returns CompletableFuture.failedFuture(IllegalStateException("no arena"))
            receive(accepted)
            paper.performTicks(1)
            receive(accepted.copy(messageId = "second-delivery"))
            paper.performTicks(1)
            verify(exactly = 1) { sessions.startNetwork(any(), any(), any()) }
        }
    }

    "leaving with a network invitation publishes exactly one denial for that offer" {
        withChallenges(network = true) {
            val offer = remoteOffer()
            receive(offer)
            controller.handleQuit(target)
            controller.handleQuit(target)
            registry.find(offer.challenge.id)?.status shouldBe ChallengeStatus.DENIED
            verify(exactly = 1) { bus.publish(match { it.challenge == offer.challenge.copy(status = ChallengeStatus.DENIED) }) }
        }
    }

    "a local echo of network acceptance starts the route once and failed snapshots cannot transfer anyone" {
        withChallenges(network = true) {
            val delayed = CompletableFuture<StoredPlayerSnapshot>()
            every { bus.publish(any()) } answers { receive(firstArg()) }
            every { arenas.select(any(), any(), any(), any()) } returns remote
            every { sessions.storeOriginSnapshot(any(), sender) } returns delayed
            every { sessions.hasOriginSnapshot(sender, any<DuelChallenge>()) } answers { delayed.isDone }
            every { sessions.storeOriginSnapshot(any(), target) } returns CompletableFuture.failedFuture(IllegalStateException("failure"))
            controller.accept(target, invite().id)
            controller.activeAcceptedMatchCount() shouldBe 1
            paper.performTicks(1)
            controller.activeAcceptedMatchCount() shouldBe 0
            verify(exactly = 1) { sessions.storeOriginSnapshot(any(), sender) }
            verify(exactly = 0) { sessions.requestRecovery(sender) }
            delayed.complete(mockk())
            paper.performTicks(2)
            verify(exactly = 1) { sessions.requestRecovery(sender) }
            verify(exactly = 0) { transfer.connect(any(), any()) }
            verify(exactly = 0) { sessions.stopExpectingNetworkMatch(any()) }
        }
    }

    "a successful origin transfer waits for both snapshots and a proxy quit does not cancel its partner" {
        withChallenges(network = true) {
            val delayed = CompletableFuture<StoredPlayerSnapshot>()
            every { bus.publish(any()) } answers { receive(firstArg()) }
            every { arenas.select(any(), any(), any(), any()) } returns remote
            every { sessions.storeOriginSnapshot(any(), sender) } returns delayed
            every { sessions.storeOriginSnapshot(any(), target) } returns CompletableFuture.completedFuture(mockk())
            every { transfer.connect(any(), remote) } returns BackendTransferResult.SENT
            controller.accept(target, invite().id)
            paper.performTicks(2)
            verify(exactly = 0) { transfer.connect(any(), any()) }
            delayed.complete(mockk())
            paper.performTicks(2)
            controller.handleQuit(sender)
            sender.disconnect()
            paper.performTicks(1)
            controller.activeAcceptedMatchCount() shouldBe 1
            verify(exactly = 1) { transfer.connect(sender, remote) }
            verify(exactly = 1) { transfer.connect(target, remote) }
            controller.handleQuit(target)
            target.disconnect()
            paper.performTicks(1)
            controller.activeAcceptedMatchCount() shouldBe 0
            verify(exactly = 0) { sessions.requestRecovery(any()) }
        }
    }

    "if the deadline crosses during arena selection only the challenger node may publish expiry" {
        withChallenges(network = true) {
            val offer = remoteOffer()
            receive(offer)
            every { arenas.select(any(), any(), any(), any()) } answers {
                now = offer.challenge.expiresAt
                local
            }
            controller.accept(target, offer.challenge.id)
            registry.find(offer.challenge.id)?.status shouldBe ChallengeStatus.EXPIRED
            controller.activeAcceptedMatchCount() shouldBe 0
            verify(exactly = 0) { bus.publish(any()) }
        }
    }

    "a busy recipient rejects the other invitation without releasing the original pair" {
        withChallenges(network = true) {
            val original = invite()
            val other = remoteOffer()
            receive(other)
            receive(other.copy(messageId = "later-offer"))
            registry.pendingFor(original.target) shouldBe listOf(original)
            verify(exactly = 1) { bus.publish(match { it.challenge == other.challenge.copy(status = ChallengeStatus.DENIED) }) }
        }
    }

    "a resolution from a different participant server cannot consume an invitation" {
        withChallenges(network = true) {
            val offer = remoteOffer()
            receive(offer)
            val cancelled = offer.copy(
                type = ChallengeMessageType.RESOLUTION,
                challenge = offer.challenge.copy(status = ChallengeStatus.CANCELLED),
            )
            val other = ServerId("parkour")
            receive(cancelled.copy(sourceServer = other, challengerCurrentServer = other))
            registry.find(offer.challenge.id) shouldBe offer.challenge
            receive(cancelled)
            registry.find(offer.challenge.id) shouldBe cancelled.challenge
        }
    }

    "a participant becoming busy during funding causes one refund and no second match" {
        withChallenges {
            val funding = CompletableFuture<WagerPrepareResult>()
            every { money.prepare(any()) } returns funding
            every { money.settle(any(), null) } returns CompletableFuture.completedFuture(WagerSettlementResult.Refunded)
            val offer = invite(stake = 100L)
            controller.accept(target, offer.id)
            paper.performTicks(1)
            controller.activeAcceptedMatchCount() shouldBe 1
            every { sessions.isEngaged(target) } returns true
            funding.complete(WagerPrepareResult.Ready)
            paper.performTicks(1)
            controller.activeAcceptedMatchCount() shouldBe 0
            verify(exactly = 1) { money.settle(MatchId(offer.id.value), null) }
            verify(exactly = 0) { sessions.start(any()) }
        }
    }

    "acceptance after permission revocation leaves the invitation untouched" {
        withChallenges {
            val pending = invite()
            val revoked = target.addAttachment(plugin, "arcduels.use", false)
            controller.accept(target, pending.id)
            registry.find(pending.id) shouldBe pending
            target.removeAttachment(revoked)
            controller.accept(target, pending.id)
            registry.find(pending.id)?.status shouldBe ChallengeStatus.ACCEPTED
        }
    }

    "loading an opponent link never accesses a Bukkit player from the statistics worker" {
        withChallenges {
            val lookup = CompletableFuture<PlayerStatistics>()
            val statistics = mockk<StatisticsRepository>()
            every { statistics.find(any()) } returns lookup
            val viewer = mockk<Player>()
            val owner = Thread.currentThread()
            every { viewer.uniqueId } answers {
                check(Thread.currentThread() === owner)
                sender.uniqueId
            }
            val links = DuelPlayerComponents(statistics, LocaleService.load(plugin))
            val link = links.load(viewer, target.uniqueId, target.name)
            CompletableFuture.runAsync { lookup.completeExceptionally(IllegalStateException("statistics unavailable")) }.join()
            link.join() shouldBe links.component(viewer, target.uniqueId, target.name)
        }
    }
})

private fun withChallenges(network: Boolean = false, test: ChallengeFixture.() -> Unit) {
    MockBukkitTestRuntime.open().use { paper ->
        val fixture = ChallengeFixture(paper, network)
        fixture.controller.use { fixture.test() }
    }
}

private class ChallengeFixture(val paper: MockBukkitTestRuntime, network: Boolean) {
    val plugin = paper.loadReadyDuelsPlugin()
    val sender = paper.addReadyDuelsPlayer(plugin, "Sender")
    val target = paper.addReadyDuelsPlayer(plugin, "Recipient")
    val local = ServerId("spawn")
    val remote = ServerId("survival")
    var now = Instant.parse("2026-09-10T12:00:00Z")
    val clock = object : Clock() {
        override fun instant(): Instant = now
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId): Clock = this
    }
    val registry = ChallengeRegistry(clock)
    val sessions = mockk<DuelSessionManager>(relaxed = true)
    val money = mockk<DuelWagerService>()
    val targets = DuelTargetDirectory(plugin, local, null)
    val fingerprint = "c".repeat(64)
    val bus = mockk<CrossServerChallengeBus>(relaxed = true)
    private val listener = slot<(CrossServerChallengeMessage) -> Unit>()
    val arenas = mockk<NetworkArenaDirectory>()
    val transfer = mockk<PlayerTransfer>(relaxed = true)
    private val rules = DuelRules(DuelMode.OWN_INVENTORY)

    init {
        every { sessions.start(any()) } returns CompletableFuture.failedFuture(IllegalStateException("no arena"))
        every { bus.subscribe(capture(listener)) } returns AutoCloseable { }
        every { arenas.select(any(), any(), any(), any()) } returns local
    }

    val controller = DuelController(
        plugin, registry, sessions, InMemoryStatisticsRepository(), LocaleService.load(plugin), targets, local,
        challengeBus = bus.takeIf { network }, arenaDirectory = arenas.takeIf { network },
        transfer = transfer, clock = clock, wagers = money, kitFingerprint = { fingerprint },
    )

    fun invite(stake: Long = 0L): DuelChallenge {
        controller.challenge(sender, targets.local(target), rules.copy(stakeMinor = stake))
        return registry.pendingFor(PlayerId(sender.uniqueId)).single()
    }

    fun receive(message: CrossServerChallengeMessage) = listener.captured(message)

    fun remoteOffer() = CrossServerChallengeMessage(
        messageId = "offer", sourceServer = remote, type = ChallengeMessageType.OFFER,
        challenge = DuelChallenge.create(PlayerId(UUID.randomUUID()), PlayerId(target.uniqueId), rules, now, Duration.ofSeconds(45)),
        kitFingerprint = null, challengerName = "Remote", targetName = target.name,
        challengerServer = remote, targetServer = local, matchServer = null,
    )
}
