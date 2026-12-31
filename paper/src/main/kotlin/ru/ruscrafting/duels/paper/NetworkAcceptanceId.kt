package ru.ruscrafting.duels.paper

import ru.ruscrafting.duels.domain.ChallengeId
import ru.ruscrafting.duels.domain.ServerId
import ru.ruscrafting.duels.redis.CrossServerChallengeMessage
import ru.ruscrafting.duels.redis.CrossServerGroupMessage
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeParseException

/**
 * v5/v6 reject extra JSON fields but accept opaque message ids. Bind the decision time
 * to the challenge and authenticated sender, retaining the existing Redis replay guard.
 * Legacy senders prove only that acceptance happened no later than first receipt.
 */
internal object NetworkAcceptanceId {
    val clockSkew: Duration = Duration.ofMillis(CrossServerGroupMessage.CLOCK_SKEW_ALLOWANCE_MILLIS)
    private const val MARKER = ":accepted-at:"

    fun encode(id: ChallengeId, source: ServerId, acceptedAt: Instant): String =
        "$id$MARKER${source.value}:$acceptedAt"

    fun read(message: CrossServerChallengeMessage, receivedAt: Instant): Instant? {
        val raw = message.messageId
        if (MARKER !in raw) return receivedAt
        val prefix = "${message.challenge.id}$MARKER${message.sourceServer.value}:"
        if (!raw.startsWith(prefix)) return null
        val at = try {
            Instant.parse(raw.substring(prefix.length))
        } catch (_: DateTimeParseException) {
            return null
        }
        if (encode(message.challenge.id, message.sourceServer, at) != raw ||
            at < message.challenge.createdAt || at >= message.challenge.expiresAt
        ) return null
        // A fast reply may arrive before the arena clock reaches the offer's creation.
        // Never manufacture a decision before creation or trust an arbitrarily future clock.
        if (Duration.between(receivedAt, at) > clockSkew) return null
        return minOf(at, receivedAt).coerceAtLeast(message.challenge.createdAt)
    }
}
