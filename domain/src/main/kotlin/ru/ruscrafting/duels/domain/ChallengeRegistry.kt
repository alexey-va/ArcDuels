package ru.ruscrafting.duels.domain

import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * One lock protects the offer, both player claims and the terminal history.
 * Player lookups only touch their own offer. No callback or I/O runs under this lock.
 */
class ChallengeRegistry(
    private val clock: Clock,
    ttl: Duration = Duration.ofSeconds(45),
) {
    private val lock = Any()
    private var ttlForNewChallenges = DuelChallenge.validateTtl(ttl)
    private val pending = mutableMapOf<ChallengeId, DuelChallenge>()
    private val pendingByPlayer = mutableMapOf<PlayerId, ChallengeId>()
    private val terminal = linkedMapOf<ChallengeId, DuelChallenge>()

    /** Existing offers keep the deadline captured at creation. */
    fun updateTtl(ttl: Duration) {
        val validatedTtl = DuelChallenge.validateTtl(ttl)
        synchronized(lock) {
            ttlForNewChallenges = validatedTtl
        }
    }

    val pendingCount: Int
        get() =
            synchronized(lock) {
                val now = clock.instant()
                pending.values.filter { !now.isBefore(it.expiresAt) }.forEach { expire(it, now) }
                pending.size
            }

    fun create(
        challenger: PlayerId,
        target: PlayerId,
        rules: DuelRules,
        arenaSelection: ArenaSelection? = null,
    ): DuelChallenge =
        synchronized(lock) {
            val now = clock.instant()
            claim(DuelChallenge.create(challenger, target, rules, now, ttlForNewChallenges, arenaSelection), now)
        }

    /** Reordered offers cannot reopen a resolved challenge or replace its terms. */
    fun register(challenge: DuelChallenge): DuelChallenge =
        synchronized(lock) {
            val now = clock.instant()
            val existing = findAt(challenge.id, now)
            if (existing != null) {
                require(existing.hasSameOffer(challenge)) { "Challenge id is already registered with different data" }
                require(existing.status == challenge.status || challenge.status == ChallengeStatus.PENDING) {
                    "Challenge id is already registered with a different resolution"
                }
                return@synchronized existing
            }
            when {
                challenge.status != ChallengeStatus.PENDING -> registerTerminal(challenge, now)
                !now.isBefore(challenge.expiresAt) -> expire(challenge, now)
                else -> claim(challenge, now)
            }
        }

    /**
     * Without an authenticated decision time, delivery must precede the offer deadline.
     * For time-stamped acceptances the controller uses [registerNetworkAcceptance].
     */
    fun registerResolution(challenge: DuelChallenge): DuelChallenge =
        synchronized(lock) {
            require(challenge.status != ChallengeStatus.PENDING) { "A network resolution must be terminal" }
            val existing = pending[challenge.id] ?: terminal[challenge.id]
            if (existing != null) {
                require(existing.hasSameOffer(challenge)) { "Challenge resolution does not match the registered challenge" }
                if (existing.status == ChallengeStatus.EXPIRED &&
                    (challenge.status == ChallengeStatus.CANCELLED || challenge.status == ChallengeStatus.DENIED)
                ) return@synchronized finish(challenge)
                if (existing.status != ChallengeStatus.PENDING) {
                    require(existing == challenge || existing.status == ChallengeStatus.EXPIRED) {
                        "Challenge already has a different terminal resolution"
                    }
                    return@synchronized existing
                }
            }
            registerTerminal(challenge, clock.instant())
        }

    /**
     * An authenticated acceptance may reach the arena after its offer expired. Only a
     * timely decision still within the transfer window can supersede passive expiry.
     * The same challenge may acquire the route only once, regardless of message id.
     */
    fun registerNetworkAcceptance(
        challenge: DuelChallenge,
        acceptedAt: Instant,
        transferTimeout: Duration,
        creationClockSkew: Duration = Duration.ZERO,
    ): Boolean =
        synchronized(lock) {
            val now = clock.instant()
            val beforeCreation = acceptedAt == challenge.createdAt && Duration.between(now, acceptedAt) <= creationClockSkew
            if (challenge.status != ChallengeStatus.ACCEPTED ||
                acceptedAt < challenge.createdAt || acceptedAt >= challenge.expiresAt ||
                (acceptedAt > now && !beforeCreation) || Duration.between(acceptedAt, now) >= transferTimeout
            ) return@synchronized false

            val existing = pending[challenge.id] ?: terminal[challenge.id]
            if (existing != null && (!existing.hasSameOffer(challenge) ||
                    (existing.status != ChallengeStatus.PENDING && existing.status != ChallengeStatus.EXPIRED))
            ) return@synchronized false
            if (pendingAt(challenge.challenger, now)?.let { it.id != challenge.id } == true ||
                pendingAt(challenge.target, now)?.let { it.id != challenge.id } == true
            ) return@synchronized false
            finish(challenge)
            true
        }

    fun resolve(
        id: ChallengeId,
        actor: PlayerId,
        status: ChallengeStatus,
    ): DuelChallenge =
        synchronized(lock) {
            val challenge = pending[id] ?: terminal[id] ?: error("Unknown challenge")
            when (status) {
                ChallengeStatus.ACCEPTED, ChallengeStatus.DENIED ->
                    require(actor == challenge.target) { "Only the challenged player can accept or deny" }
                ChallengeStatus.CANCELLED ->
                    require(actor == challenge.challenger) { "Only the challenger can cancel" }
                ChallengeStatus.PENDING, ChallengeStatus.EXPIRED ->
                    error("Unsupported explicit challenge resolution")
            }
            finish(challenge.resolve(status, clock.instant()))
        }

    fun find(id: ChallengeId): DuelChallenge? = expireIfDue(id)

    /** Scheduled expiry and command lookups both use the same inclusive deadline. */
    fun expireIfDue(id: ChallengeId): DuelChallenge? =
        synchronized(lock) { findAt(id, clock.instant()) }

    fun pendingFor(playerId: PlayerId): List<DuelChallenge> =
        synchronized(lock) { listOfNotNull(pendingAt(playerId, clock.instant())) }

    fun hasIncomingChallenge(playerId: PlayerId): Boolean =
        synchronized(lock) { pendingAt(playerId, clock.instant())?.target == playerId }

    internal fun retainedChallengeCount(): Int = synchronized(lock) { pending.size + terminal.size }

    private fun pendingAt(playerId: PlayerId, now: Instant): DuelChallenge? =
        pendingByPlayer[playerId]?.let { findAt(it, now) }?.takeIf { it.status == ChallengeStatus.PENDING }

    private fun findAt(id: ChallengeId, now: Instant): DuelChallenge? {
        val challenge = pending[id] ?: return terminal[id]
        return if (now.isBefore(challenge.expiresAt)) challenge else expire(challenge, now)
    }

    private fun claim(challenge: DuelChallenge, now: Instant): DuelChallenge {
        check(pendingAt(challenge.challenger, now) == null) { "The challenger already has a pending challenge" }
        check(pendingAt(challenge.target, now) == null) { "The target already has a pending challenge" }
        pending[challenge.id] = challenge
        pendingByPlayer[challenge.challenger] = challenge.id
        pendingByPlayer[challenge.target] = challenge.id
        return challenge
    }

    private fun expire(challenge: DuelChallenge, now: Instant): DuelChallenge =
        finish(challenge.resolve(ChallengeStatus.EXPIRED, now))

    private fun registerTerminal(challenge: DuelChallenge, now: Instant): DuelChallenge =
        if (challenge.status == ChallengeStatus.ACCEPTED && !now.isBefore(challenge.expiresAt)) {
            finish(challenge.copy(status = ChallengeStatus.EXPIRED))
        } else {
            finish(challenge)
        }

    private fun finish(challenge: DuelChallenge): DuelChallenge {
        pending.remove(challenge.id)
        pendingByPlayer.remove(challenge.challenger, challenge.id)
        pendingByPlayer.remove(challenge.target, challenge.id)
        terminal[challenge.id] = challenge
        if (terminal.size > MAX_RETAINED_TERMINAL) terminal.remove(terminal.keys.first())
        return challenge
    }

    private fun DuelChallenge.hasSameOffer(other: DuelChallenge): Boolean = copy(status = other.status) == other

    private companion object {
        const val MAX_RETAINED_TERMINAL = 1_024
    }
}
