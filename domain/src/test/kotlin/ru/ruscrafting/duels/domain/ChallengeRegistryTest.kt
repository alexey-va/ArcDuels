package ru.ruscrafting.duels.domain

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CompletableFuture

class ChallengeRegistryTest : StringSpec({
    val first = PlayerId(UUID.fromString("00000000-0000-0000-0000-000000000001"))
    val second = PlayerId(UUID.fromString("00000000-0000-0000-0000-000000000002"))
    val clock = Clock.fixed(Instant.parse("2026-08-13T10:00:00Z"), ZoneOffset.UTC)

    "only target may accept a challenge" {
        val registry = ChallengeRegistry(clock)
        val challenge = registry.create(first, second, DuelRules(DuelMode.OWN_INVENTORY))

        shouldThrow<IllegalArgumentException> {
            registry.resolve(challenge.id, first, ChallengeStatus.ACCEPTED)
        }
        registry.resolve(challenge.id, second, ChallengeStatus.ACCEPTED).status shouldBe ChallengeStatus.ACCEPTED
    }

    "reports only active incoming challenges" {
        val registry = ChallengeRegistry(clock)
        registry.create(first, second, DuelRules(DuelMode.OWN_INVENTORY))

        registry.hasIncomingChallenge(second) shouldBe true
        registry.hasIncomingChallenge(first) shouldBe false
        registry.hasIncomingChallenge(PlayerId(UUID.randomUUID())) shouldBe false
    }

    "explicit arena selection is immutable challenge state" {
        val registry = ChallengeRegistry(clock)
        val selection = ArenaSelection(ServerId("spawn"), ArenaId("kit-test"))

        val challenge = registry.create(first, second, DuelRules(DuelMode.OWN_INVENTORY), selection)

        challenge.arenaSelection shouldBe selection
        registry.resolve(challenge.id, second, ChallengeStatus.ACCEPTED).arenaSelection shouldBe selection
    }

    "network challenge registration is idempotent but rejects conflicting payloads" {
        val clock = Clock.fixed(Instant.parse("2026-08-14T09:00:00Z"), ZoneOffset.UTC)
        val registry = ChallengeRegistry(clock)
        val first = PlayerId(UUID.randomUUID())
        val second = PlayerId(UUID.randomUUID())
        val challenge = DuelChallenge.create(first, second, DuelRules(DuelMode.OWN_INVENTORY), clock.instant(), Duration.ofSeconds(45))

        registry.register(challenge) shouldBe challenge
        registry.register(challenge) shouldBe challenge
        shouldThrow<IllegalArgumentException> {
            registry.register(challenge.copy(target = PlayerId(UUID.randomUUID())))
        }
    }

    "network resolution releases the pending player pair" {
        val clock = Clock.fixed(Instant.parse("2026-08-14T09:00:00Z"), ZoneOffset.UTC)
        val registry = ChallengeRegistry(clock)
        val first = PlayerId(UUID.randomUUID())
        val second = PlayerId(UUID.randomUUID())
        val challenge = DuelChallenge.create(first, second, DuelRules(DuelMode.OWN_INVENTORY), clock.instant(), Duration.ofSeconds(45))
        registry.register(challenge)

        registry.registerResolution(challenge.resolve(ChallengeStatus.DENIED, clock.instant()))

        shouldThrow<IllegalArgumentException> {
            registry.registerResolution(challenge.resolve(ChallengeStatus.ACCEPTED, clock.instant()))
        }

        registry.create(first, second, DuelRules(DuelMode.OWN_INVENTORY)).status shouldBe ChallengeStatus.PENDING
    }

    "late offer delivery keeps an already received network resolution" {
        val registry = ChallengeRegistry(clock)
        val challenge = DuelChallenge.create(first, second, DuelRules(DuelMode.OWN_INVENTORY), clock.instant(), Duration.ofSeconds(45))
        val resolved = challenge.resolve(ChallengeStatus.ACCEPTED, clock.instant())

        registry.registerResolution(resolved) shouldBe resolved

        registry.register(challenge) shouldBe resolved
        registry.find(challenge.id) shouldBe resolved
    }

    "expired remote offer never claims its players" {
        var now = Instant.parse("2026-08-14T09:00:00Z")
        val mutableClock =
            object : Clock() {
                override fun getZone(): ZoneId = ZoneOffset.UTC

                override fun withZone(zone: ZoneId): Clock = this

                override fun instant(): Instant = now
            }
        val registry = ChallengeRegistry(mutableClock)
        val challenge = DuelChallenge.create(first, second, DuelRules(DuelMode.OWN_INVENTORY), now, Duration.ofSeconds(1))
        now = now.plusSeconds(1)

        registry.register(challenge).status shouldBe ChallengeStatus.EXPIRED
        registry.pendingFor(first) shouldBe emptyList()
        registry.hasIncomingChallenge(second) shouldBe false
        registry.create(first, second, DuelRules(DuelMode.OWN_INVENTORY)).status shouldBe ChallengeStatus.PENDING
    }

    "racing local accept and cancel commit one decision and release exactly their pair" {
        val registry = ChallengeRegistry(clock)
        val offer = registry.create(first, second, DuelRules(DuelMode.OWN_INVENTORY))
        val signal = CompletableFuture<Unit>()
        fun decide(actor: PlayerId, status: ChallengeStatus) = signal.thenApplyAsync {
            try {
                registry.resolve(offer.id, actor, status)
            } catch (_: IllegalArgumentException) {
                null // The other actor already resolved the offer.
            }
        }
        val responses = listOf(decide(first, ChallengeStatus.CANCELLED), decide(second, ChallengeStatus.ACCEPTED))
        signal.complete(Unit)
        responses.mapNotNull { it.join() }.single() shouldBe registry.find(offer.id)
        registry.create(second, first, offer.rules).status shouldBe ChallengeStatus.PENDING
    }

    "the first remote acceptance must arrive before expiry even without a prior lookup or offer" {
        val deadline = clock.instant()
        val offer = DuelChallenge.create(first, second, DuelRules(DuelMode.OWN_INVENTORY), deadline.minusSeconds(45), Duration.ofSeconds(45))
        val accepted = offer.resolve(ChallengeStatus.ACCEPTED, deadline.minusNanos(1))
        val host = ChallengeRegistry(clock)
        host.registerResolution(accepted).status shouldBe ChallengeStatus.EXPIRED
        host.register(offer).status shouldBe ChallengeStatus.EXPIRED

        var instant = deadline.minusNanos(1)
        val mutableClock = object : Clock() {
            override fun getZone(): ZoneId = ZoneOffset.UTC
            override fun withZone(zone: ZoneId): Clock = this
            override fun instant(): Instant = instant
        }
        val origin = ChallengeRegistry(mutableClock)
        origin.register(offer)
        val onTime = ChallengeRegistry(mutableClock)
        onTime.registerResolution(accepted) shouldBe accepted
        instant = deadline
        origin.registerResolution(accepted).status shouldBe ChallengeStatus.EXPIRED
        origin.pendingFor(first) shouldBe emptyList()
        onTime.registerResolution(accepted) shouldBe accepted
    }

    "only a timely network decision can replace passive expiry within the original transfer window" {
        val deadline = clock.instant()
        val acceptedAt = deadline.minusMillis(1)
        val offer = DuelChallenge.create(first, second, DuelRules(DuelMode.OWN_INVENTORY), deadline.minusSeconds(45), Duration.ofSeconds(45))
        val accepted = offer.resolve(ChallengeStatus.ACCEPTED, acceptedAt)
        val timeout = Duration.ofSeconds(30)
        val registry = ChallengeRegistry(clock)
        registry.register(offer).status shouldBe ChallengeStatus.EXPIRED
        registry.registerNetworkAcceptance(accepted, deadline, timeout) shouldBe false
        registry.registerNetworkAcceptance(accepted, offer.createdAt.minusNanos(1), timeout) shouldBe false
        registry.registerNetworkAcceptance(accepted.copy(rules = offer.rules.copy(bestOf = 3)), acceptedAt, timeout) shouldBe false
        registry.registerNetworkAcceptance(accepted, acceptedAt, timeout) shouldBe true
        registry.registerNetworkAcceptance(accepted, acceptedAt.minusMillis(1), timeout) shouldBe false
        registry.find(offer.id) shouldBe accepted

        val tooLate = ChallengeRegistry(Clock.fixed(acceptedAt.plus(timeout), ZoneOffset.UTC))
        tooLate.registerNetworkAcceptance(accepted, acceptedAt, timeout) shouldBe false
        tooLate.find(offer.id) shouldBe null
        val future = ChallengeRegistry(Clock.fixed(acceptedAt.minusMillis(1), ZoneOffset.UTC))
        future.registerNetworkAcceptance(accepted, acceptedAt, timeout) shouldBe false
    }

    "a delayed acceptance cannot override a cancellation or take a player from a newer invitation" {
        val offer = DuelChallenge.create(first, second, DuelRules(DuelMode.OWN_INVENTORY), clock.instant().minusSeconds(1), Duration.ofSeconds(1))
        val acceptedAt = offer.expiresAt.minusMillis(1)
        val accepted = offer.resolve(ChallengeStatus.ACCEPTED, acceptedAt)
        val timeout = Duration.ofSeconds(30)
        val cancelled = ChallengeRegistry(Clock.fixed(acceptedAt, ZoneOffset.UTC))
        cancelled.register(offer)
        cancelled.resolve(offer.id, first, ChallengeStatus.CANCELLED)
        cancelled.registerNetworkAcceptance(accepted, acceptedAt, timeout) shouldBe false
        cancelled.find(offer.id)?.status shouldBe ChallengeStatus.CANCELLED

        val lateCancel = ChallengeRegistry(clock)
        lateCancel.register(offer).status shouldBe ChallengeStatus.EXPIRED
        lateCancel.registerResolution(offer.copy(status = ChallengeStatus.CANCELLED))
        lateCancel.registerNetworkAcceptance(accepted, acceptedAt, timeout) shouldBe false
        lateCancel.find(offer.id)?.status shouldBe ChallengeStatus.CANCELLED

        val busy = ChallengeRegistry(clock)
        busy.register(offer)
        val newer = busy.create(second, PlayerId(UUID.randomUUID()), offer.rules)
        busy.registerNetworkAcceptance(accepted, acceptedAt, timeout) shouldBe false
        busy.pendingFor(second) shouldBe listOf(newer)
        busy.find(offer.id)?.status shouldBe ChallengeStatus.EXPIRED
    }

    "network resolution cannot replace the arena selected in the offer" {
        val registry = ChallengeRegistry(clock)
        val selected = ArenaSelection(ServerId("spawn"), ArenaId("kit-test"))
        val challenge = registry.create(first, second, DuelRules(DuelMode.OWN_INVENTORY), selected)

        shouldThrow<IllegalArgumentException> {
            registry.registerResolution(
                challenge.resolve(ChallengeStatus.ACCEPTED, clock.instant())
                    .copy(arenaSelection = ArenaSelection(ServerId("parkour"), ArenaId("kit1"))),
            )
        }
        registry.find(challenge.id)?.status shouldBe ChallengeStatus.PENDING
        registry.find(challenge.id)?.arenaSelection shouldBe selected
    }

    "expired challenge cannot be accepted" {
        var now = Instant.parse("2026-08-13T10:00:00Z")
        val mutableClock =
            object : Clock() {
                override fun getZone(): ZoneId = ZoneOffset.UTC

                override fun withZone(zone: ZoneId): Clock = this

                override fun instant(): Instant = now
            }
        val registry = ChallengeRegistry(mutableClock, Duration.ofSeconds(1))
        val challenge = registry.create(first, second, DuelRules(DuelMode.OWN_INVENTORY))
        now = now.plusSeconds(2)

        registry.find(challenge.id)?.status shouldBe ChallengeStatus.EXPIRED
    }

    "scheduled expiry transition is idempotent and releases the pair" {
        var now = Instant.parse("2026-08-13T10:00:00Z")
        val mutableClock =
            object : Clock() {
                override fun getZone(): ZoneId = ZoneOffset.UTC
                override fun withZone(zone: ZoneId): Clock = this
                override fun instant(): Instant = now
            }
        val registry = ChallengeRegistry(mutableClock, Duration.ofSeconds(1))
        val challenge = registry.create(first, second, DuelRules(DuelMode.OWN_INVENTORY))

        registry.expireIfDue(challenge.id)?.status shouldBe ChallengeStatus.PENDING
        now = now.plusSeconds(1)
        registry.expireIfDue(challenge.id)?.status shouldBe ChallengeStatus.EXPIRED
        registry.expireIfDue(challenge.id)?.status shouldBe ChallengeStatus.EXPIRED
        registry.create(second, first, DuelRules(DuelMode.OWN_INVENTORY)).status shouldBe ChallengeStatus.PENDING
    }

    "reverse duplicate is rejected and expiry releases the pair" {
        var now = Instant.parse("2026-08-13T10:00:00Z")
        val mutableClock =
            object : Clock() {
                override fun getZone(): ZoneId = ZoneOffset.UTC
                override fun withZone(zone: ZoneId): Clock = this
                override fun instant(): Instant = now
            }
        val registry = ChallengeRegistry(mutableClock, Duration.ofSeconds(1))
        registry.create(first, second, DuelRules(DuelMode.OWN_INVENTORY))

        shouldThrow<IllegalStateException> {
            registry.create(second, first, DuelRules(DuelMode.OWN_INVENTORY))
        }

        now = now.plusSeconds(2)
        registry.create(second, first, DuelRules(DuelMode.OWN_INVENTORY)).status shouldBe ChallengeStatus.PENDING
    }

    "one player cannot participate in two pending challenges" {
        val registry = ChallengeRegistry(clock)
        val third = PlayerId(UUID.randomUUID())
        val fourth = PlayerId(UUID.randomUUID())
        val pending = registry.create(first, second, DuelRules(DuelMode.OWN_INVENTORY))

        shouldThrow<IllegalStateException> {
            registry.create(first, third, DuelRules(DuelMode.OWN_INVENTORY))
        }
        shouldThrow<IllegalStateException> {
            registry.create(third, second, DuelRules(DuelMode.OWN_INVENTORY))
        }

        registry.resolve(pending.id, second, ChallengeStatus.DENIED)
        registry.create(first, third, DuelRules(DuelMode.OWN_INVENTORY)).status shouldBe ChallengeStatus.PENDING
        registry.create(second, fourth, DuelRules(DuelMode.OWN_INVENTORY)).status shouldBe ChallengeStatus.PENDING
    }

    "challenge TTL is bounded" {
        shouldThrow<IllegalArgumentException> {
            DuelChallenge.create(first, second, DuelRules(DuelMode.OWN_INVENTORY), clock.instant(), Duration.ZERO)
        }
        shouldThrow<IllegalArgumentException> {
            DuelChallenge.create(first, second, DuelRules(DuelMode.OWN_INVENTORY), clock.instant(), Duration.ofMinutes(11))
        }
    }

    "TTL update preserves existing challenge deadlines and pending entries" {
        val registry = ChallengeRegistry(clock, Duration.ofSeconds(45))
        val existing = registry.create(first, second, DuelRules(DuelMode.OWN_INVENTORY))
        val third = PlayerId(UUID.randomUUID())
        registry.pendingCount shouldBe 1

        registry.updateTtl(Duration.ofSeconds(90))

        registry.find(existing.id)?.expiresAt shouldBe clock.instant().plusSeconds(45)
        registry.pendingCount shouldBe 1
        registry.pendingFor(first).map(DuelChallenge::id) shouldBe listOf(existing.id)
        shouldThrow<IllegalStateException> {
            registry.create(first, third, DuelRules(DuelMode.OWN_INVENTORY))
        }
    }

    "new challenges use the latest TTL" {
        val registry = ChallengeRegistry(clock, Duration.ofSeconds(45))
        registry.updateTtl(Duration.ofSeconds(90))

        val challenge = registry.create(first, second, DuelRules(DuelMode.OWN_INVENTORY))

        challenge.expiresAt shouldBe clock.instant().plusSeconds(90)
        registry.pendingCount shouldBe 1
    }

    "invalid TTL update is rejected without replacing the previous value" {
        val registry = ChallengeRegistry(clock, Duration.ofSeconds(45))

        listOf(Duration.ZERO, Duration.ofSeconds(-1), Duration.ofMinutes(10).plusNanos(1)).forEach { invalidTtl ->
            shouldThrow<IllegalArgumentException> {
                registry.updateTtl(invalidTtl)
            }
        }

        val challenge = registry.create(first, second, DuelRules(DuelMode.OWN_INVENTORY))
        challenge.expiresAt shouldBe clock.instant().plusSeconds(45)
        registry.pendingCount shouldBe 1
    }

    "resolved challenge history remains bounded on a long-running server" {
        val registry = ChallengeRegistry(clock)
        repeat(2_000) {
            val challenge = registry.create(first, second, DuelRules(DuelMode.OWN_INVENTORY))
            registry.resolve(challenge.id, second, ChallengeStatus.DENIED)
        }

        registry.retainedChallengeCount() shouldBe 1_024
        registry.pendingFor(first) shouldBe emptyList()
    }
})
