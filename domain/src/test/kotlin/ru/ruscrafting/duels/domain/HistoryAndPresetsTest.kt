package ru.ruscrafting.duels.domain

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors

class HistoryAndPresetsTest : StringSpec({
    "history keeps complete replayable rules, perspective and head to head" {
        val repository = InMemoryStatisticsRepository()
        val first = PlayerId(UUID.fromString("00000000-0000-0000-0000-000000000101"))
        val second = PlayerId(UUID.fromString("00000000-0000-0000-0000-000000000102"))
        repository.rememberPlayerName(first, "First").get()
        repository.rememberPlayerName(second, "Second").get()
        val older =
            MatchOutcome(
                MatchId(UUID.fromString("00000000-0000-0000-0000-000000000103")),
                first,
                second,
                DuelMode.KIT,
                KitId("boxing"),
                ranked = true,
                ServerId("spawn"),
                Instant.parse("2026-08-15T10:00:00Z"),
                DuelObjectiveType.BOXING,
                ArenaId("kit-test"),
                3,
                CombatModifiers(false, false, false, false, boxingHitsToWin = 50),
                2,
                1,
                MatchEndReason.OBJECTIVE,
            )
        val newer =
            MatchOutcome(
                MatchId(UUID.fromString("00000000-0000-0000-0000-000000000104")),
                second,
                first,
                DuelMode.OWN_INVENTORY,
                null,
                ranked = false,
                ServerId("spawn"),
                Instant.parse("2026-08-15T11:00:00Z"),
                arenaId = ArenaId("snow"),
                endReason = MatchEndReason.FORFEIT,
            )
        repository.record(older).get()
        repository.record(newer).get()

        val history = repository.recentMatches(first, 10).get()
        history.map { it.outcome.matchId } shouldContainExactly listOf(newer.matchId, older.matchId)
        history[0].wonBy(first) shouldBe false
        history[0].scoreFor(first) shouldBe (0 to 1)
        history[1].opponentNameOf(first) shouldBe "Second"
        repository.findMatch(older.matchId).get()?.outcome shouldBe older
        repository.headToHead(first, second).get().let {
            it.firstWins shouldBe 1
            it.secondWins shouldBe 1
            it.matches shouldBe 2
            it.lastCompletedAt shouldBe newer.completedAt
        }
    }

    "preset creation, replacement and deletion compare the stored millisecond snapshot" {
        val repository = InMemoryStatisticsRepository()
        val player = PlayerId(UUID.randomUUID())
        val initial = DuelPreset(player, 1, DuelRules(DuelMode.OWN_INVENTORY), null, Instant.parse("2026-08-15T12:00:00.123999Z"))
        repository.compareAndSet(player, 1, null, initial).get() shouldBe true
        repository.compareAndSet(player, 1, null, initial).get() shouldBe false
        repository.presets(player).get().single().updatedAt shouldBe Instant.parse("2026-08-15T12:00:00.123Z")

        val replacement =
            DuelPreset(
                player,
                1,
                DuelRules(DuelMode.KIT, KitId("classic"), ranked = true, bestOf = 3),
                ArenaSelection(ServerId("spawn"), ArenaId("kit-test")),
                Instant.parse("2026-08-15T12:01:00Z"),
            )
        repository.compareAndSet(player, 1, initial, replacement).get() shouldBe true
        repository.compareAndSet(player, 1, replacement.copy(updatedAt = initial.updatedAt), null).get() shouldBe false
        repository.presets(player).get() shouldContainExactly listOf(replacement)
        repository.compareAndSet(player, 1, replacement, null).get() shouldBe true
        repository.compareAndSet(player, 1, replacement, null).get() shouldBe false
        repository.compareAndSet(player, 1, replacement, initial).get() shouldBe false
        repository.presets(player).get() shouldContainExactly emptyList()
    }

    "a stale delete cannot erase a replacement made within the same millisecond" {
        val repository = InMemoryStatisticsRepository()
        val player = PlayerId(UUID.randomUUID())
        val initial = DuelPreset(player, 1, DuelRules(DuelMode.OWN_INVENTORY), null, Instant.parse("2026-08-15T12:00:00.123Z"))
        val newer = initial.copy(rules = initial.rules.copy(bestOf = 3))
        repository.compareAndSet(player, 1, null, initial).get() shouldBe true
        val expected = repository.presets(player).get().single()
        repository.compareAndSet(player, 1, initial, newer).get() shouldBe true
        repository.compareAndSet(player, 1, expected, null).get() shouldBe false
        repository.compareAndSet(player, 1, expected, initial).get() shouldBe false
        repository.presets(player).get() shouldContainExactly listOf(newer)
    }

    "concurrent saves from the same preset screen commit exactly one replacement" {
        val repository = InMemoryStatisticsRepository()
        val player = PlayerId(UUID.randomUUID())
        val initial = DuelPreset(player, 1, DuelRules(DuelMode.OWN_INVENTORY), null, Instant.EPOCH)
        repository.compareAndSet(player, 1, null, initial).join() shouldBe true
        val committed = Executors.newFixedThreadPool(4).use { executor ->
            List(32) { index ->
                val next = initial.copy(updatedAt = initial.updatedAt.plusMillis(index + 1L))
                CompletableFuture.supplyAsync({
                    if (repository.compareAndSet(player, 1, initial, next).join()) next else null
                }, executor)
            }.mapNotNull { it.join() }
        }
        committed.size shouldBe 1
        repository.presets(player).join() shouldContainExactly committed
    }

    "preset changes reject snapshots for a different key without touching either slot" {
        val repository = InMemoryStatisticsRepository()
        val player = PlayerId(UUID.randomUUID())
        val other = PlayerId(UUID.randomUUID())
        val preset = DuelPreset(player, 1, DuelRules(DuelMode.OWN_INVENTORY), null, Instant.EPOCH)
        repository.compareAndSet(player, 1, null, preset).get() shouldBe true
        shouldThrow<IllegalArgumentException> { repository.compareAndSet(other, 1, preset, null) }
        shouldThrow<IllegalArgumentException> { repository.compareAndSet(player, 1, preset, preset.copy(slot = 2)) }
        shouldThrow<IllegalArgumentException> { repository.compareAndSet(player, 0, null, null) }
        shouldThrow<IllegalArgumentException> {
            preset.copy(slot = MAX_DUEL_PRESETS + 1)
        }
        repository.presets(player).get() shouldContainExactly listOf(preset)
        repository.presets(other).get() shouldContainExactly emptyList()
    }
})
