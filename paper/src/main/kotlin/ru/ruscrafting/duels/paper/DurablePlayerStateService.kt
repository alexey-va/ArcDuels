package ru.ruscrafting.duels.paper

import ru.arc.core.BudgetedTaskQueue
import java.util.concurrent.Executor
import org.bukkit.entity.Player
import org.bukkit.plugin.java.JavaPlugin
import ru.arc.paper.playerstate.PaperPlayerStateCodec
import ru.arc.paper.playerstate.PaperPlayerStateEnvelope
import ru.arc.paper.playerstate.PaperPlayerStateSnapshot
import ru.arc.persistence.DurableAcknowledgementOutcome
import ru.arc.persistence.DurableRecoveryCompletion
import ru.arc.persistence.DurableRecoveryWorkflow
import ru.ruscrafting.duels.domain.MAX_MULTIPLAYER_PARTICIPANTS
import ru.ruscrafting.duels.domain.MatchId
import ru.ruscrafting.duels.domain.PlayerId
import ru.ruscrafting.duels.domain.PlayerStateEscrow
import ru.ruscrafting.duels.domain.PlayerStateEscrowRepository
import ru.ruscrafting.duels.domain.ServerId
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.util.UUID
import java.util.Base64
import java.util.HexFormat
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

internal data class StoredPlayerSnapshot(
    val state: RestorablePlayerSnapshot,
    val escrow: PlayerStateEscrow,
)

internal data class RetentionDrainReport(
    val observed: Int,
    val acknowledged: Int,
    val failed: Int,
    val timedOut: Int,
)

internal class DurablePlayerStateService(
    private val plugin: JavaPlugin,
    private val serverId: ServerId,
    private val repository: PlayerStateEscrowRepository,
    private val clock: Clock = Clock.systemUTC(),
    private val retention: Duration = Duration.ofDays(7),
    private val reconciliationDelay: Duration = Duration.ofSeconds(5),
    private val nativeWork: BudgetedTaskQueue? = null,
    private val worker: Executor = Executor { it.run() },
) {
    private val coreCodec = PaperPlayerStateCodec(maxPayloadBytes = MAX_ESCROW_PAYLOAD_BYTES)
    private val pending = ConcurrentHashMap<UUID, PlayerStateEscrow>()
    private val retentions = ConcurrentHashMap<UUID, CompletableFuture<Unit>>()
    private val purgeInFlight = AtomicBoolean()
    private val recoveryWorkflow = DurableRecoveryWorkflow<PlayerStateEscrow, StoredPlayerSnapshot>(
        commit = ::commitExact,
        sameContent = PlayerStateEscrow::sameContent,
        acknowledge = { committed, _ -> acknowledgeExact(committed) },
    )

    init {
        require(!retention.isZero && !retention.isNegative) { "Player snapshot retention must be positive" }
        require(!reconciliationDelay.isNegative) { "MySQL reconciliation delay cannot be negative" }
    }

    /** Worker validation completes before the runtime admits any recovery/start request. */
    fun loadPending(timeoutMillis: Long): CompletableFuture<Int> {
        require(timeoutMillis > 0L)
        return repository.pending(serverId).thenApplyAsync({ loaded ->
            loaded.forEach { escrow ->
                verifyChecksum(escrow)
                check(pending.putIfAbsent(escrow.playerId.value, escrow) == null) {
                    "Duplicate pending player escrow for ${escrow.playerId}"
                }
            }
            loaded.size
        }, worker)
    }

    fun storePair(
        matchId: MatchId,
        first: Player,
        second: Player,
        inventoryReplaced: Boolean,
    ): CompletableFuture<Map<UUID, StoredPlayerSnapshot>> =
        storeAll(matchId, listOf(first, second), inventoryReplaced)

    fun storeAll(
        matchId: MatchId,
        players: Collection<Player>,
        inventoryReplaced: Boolean,
    ): CompletableFuture<Map<UUID, StoredPlayerSnapshot>> {
        check(plugin.server.isPrimaryThread) { "Player state must be captured on the Paper primary thread" }
        require(players.size in 2..MAX_MULTIPLAYER_PARTICIPANTS) {
            "Atomic match escrow requires 2..$MAX_MULTIPLAYER_PARTICIPANTS player states"
        }
        require(players.map(Player::getUniqueId).distinct().size == players.size) { "Match escrow players must be distinct" }
        val captures = players.map { captureAsync(matchId, it, inventoryReplaced) }
        return CompletableFuture.allOf(*captures.toTypedArray()).thenApplyAsync({
            captures.map { it.join() }
        }, worker).thenCompose { stored ->
            val escrows = stored.map(StoredPlayerSnapshot::escrow)
            repository.saveAll(escrows).handle { _, failure ->
                if (failure == null) CompletableFuture.completedFuture(Unit)
                else reconcileUnknownSave(escrows, failure.unwrapCompletion())
            }.thenCompose { it }.thenApply {
                stored.associateBy { snapshot -> snapshot.escrow.playerId.value.also { pending[it] = snapshot.escrow } }
            }
        }
    }

    fun store(matchId: MatchId, player: Player, inventoryReplaced: Boolean): CompletableFuture<StoredPlayerSnapshot> {
        check(plugin.server.isPrimaryThread) { "Player state must be captured on the Paper primary thread" }
        return captureAsync(matchId, player, inventoryReplaced).thenCompose { stored ->
            recoveryWorkflow.commitThenMutate(stored.escrow) { committed ->
                CompletableFuture.completedFuture(stored.copy(escrow = committed).also { pending[committed.playerId.value] = committed })
            }.thenApply { it.mutation }
        }
    }


    private fun commitExact(expected: PlayerStateEscrow): CompletableFuture<PlayerStateEscrow> =
        repository.save(expected)
            .handle { _, failure ->
                if (failure == null) CompletableFuture.completedFuture(Unit)
                else reconcileUnknownSave(expected, failure.unwrapCompletion())
            }.thenCompose { it }
            .thenApply { expected }

    private fun acknowledgeExact(expected: PlayerStateEscrow): CompletableFuture<DurableAcknowledgementOutcome> {
        val restoredAt = clock.instant()
        return repository.retainRestored(expected, restoredAt, restoredAt.plus(retention)).thenCompose { retained ->
            if (retained) return@thenCompose CompletableFuture.completedFuture(DurableAcknowledgementOutcome.ACKNOWLEDGED)
            repository.findPending(expected.playerId).thenApply { current ->
                when {
                    current == null -> DurableAcknowledgementOutcome.ALREADY_ACKNOWLEDGED
                    !current.sameContent(expected) -> DurableAcknowledgementOutcome.CONTENT_MISMATCH
                    else -> error("Escrow archival did not match the restored snapshot")
                }
            }
        }
    }
    /** Only preserved origins need escrow; a mixed disposable-host match can have one. */
    fun findMatchSnapshots(
        matchId: MatchId,
        origins: Map<PlayerId, ServerId>,
    ): CompletableFuture<Map<PlayerId, PlayerStateEscrow>> {
        require(origins.size in 1..MAX_MULTIPLAYER_PARTICIPANTS) {
            "A network lookup requires 1..$MAX_MULTIPLAYER_PARTICIPANTS origin snapshots"
        }
        val lookups = origins.keys.associateWith(repository::findPending)
        return CompletableFuture.allOf(*lookups.values.toTypedArray())
            .thenApplyAsync({
                val snapshots = lookups.values.mapNotNull(CompletableFuture<PlayerStateEscrow?>::join)
                    .associateBy(PlayerStateEscrow::playerId)
                check(snapshots.size == origins.size) { "Every origin inventory snapshot must exist before arena transfer" }
                origins.forEach { (playerId, origin) ->
                    val escrow = requireNotNull(snapshots[playerId]) { "Missing origin snapshot for $playerId" }
                    verifyChecksum(escrow)
                    check(escrow.matchId == matchId) { "Origin snapshot for $playerId belongs to another match" }
                    check(escrow.serverId == origin) { "Origin snapshot for $playerId belongs to ${escrow.serverId}, not $origin" }
                }
                snapshots.forEach { (playerId, escrow) -> pending[playerId.value] = escrow }
                snapshots
            }, worker)
    }

    fun pending(playerId: UUID): PlayerStateEscrow? = pending[playerId]

    fun isPending(playerId: UUID): Boolean = pending.containsKey(playerId)

    fun pendingCount(): Int = pending.size

    /** Drops an arena host's borrowed cache on disconnect; the origin keeps durable recovery ownership. */
    fun forgetRemotePending(playerId: UUID) {
        val escrow = pending[playerId] ?: return
        if (!isLocal(escrow)) pending.remove(playerId, escrow)
    }

    fun discover(playerId: UUID): CompletableFuture<PlayerStateEscrow?> {
        val cached = pending[playerId]
        return repository.findPending(PlayerId(playerId)).handleAsync({ escrow, failure ->
            if (failure == null && escrow != null) verifyChecksum(escrow)
            // A join lookup may finish after a capture, retention or another lookup.
            // Publish only against the exact entry we observed before dispatch.
            pending.compute(playerId) { _, current ->
                when {
                    current !== cached -> current
                    failure != null -> current ?: throw failure
                    else -> escrow
                }
            }
        }, worker)
    }

    fun isLocal(escrow: PlayerStateEscrow): Boolean = escrow.serverId == serverId

    fun latestRetained(playerId: UUID): CompletableFuture<PlayerStateEscrow?> =
        repository.findLatestRetained(PlayerId(playerId)).thenApplyAsync({ escrow ->
            escrow?.also(::verifyChecksum)
        }, worker)

    /** Worker prepares authenticated opaque blobs; the shared queue binds one native inventory. */
    fun decodeAsync(escrow: PlayerStateEscrow, player: Player, forArena: Boolean = false): CompletableFuture<StoredPlayerSnapshot> {
        check(plugin.server.isPrimaryThread)
        val fallbackWorld = if (forArena) player.world else null
        return runCatching { CompletableFuture.supplyAsync({
            require(forArena || escrow.serverId == serverId) { "Player escrow belongs to another server" }
            require(escrow.formatVersion == CORE_ESCROW_FORMAT_VERSION) { "Unsupported player escrow format" }
            coreCodec.prepareDecode(escrow.coreEnvelope()).also {
                require(it.playerId == escrow.playerId.value) { "Player escrow identity does not match its authenticated payload" }
            }
        }, worker) }.getOrElse { CompletableFuture.failedFuture(it) }.thenCompose { prepared ->
            val bind = { StoredPlayerSnapshot(PlayerSnapshot.fromCore(coreCodec.decode(prepared), fallbackWorld), escrow) }
            nativeWork?.call({ plugin.isEnabled && player.isOnline }, bind)
                ?: runCatching { CompletableFuture.completedFuture(bind()) }.getOrElse { CompletableFuture.failedFuture(it) }
        }
    }

    /** Synchronous compatibility for isolated fixtures; production recovery uses [decodeAsync]. */
    fun decode(escrow: PlayerStateEscrow): StoredPlayerSnapshot {
        verifyChecksum(escrow)
        require(escrow.serverId == serverId) { "Player escrow belongs to ${escrow.serverId}, not $serverId" }
        require(escrow.formatVersion == CORE_ESCROW_FORMAT_VERSION) { "Unsupported player escrow format" }
        val state = PlayerSnapshot.fromCore(coreCodec.decode(escrow.coreEnvelope()))
        return StoredPlayerSnapshot(state, escrow)
    }

    fun decodeForArena(
        escrow: PlayerStateEscrow,
        player: Player,
    ): StoredPlayerSnapshot {
        verifyChecksum(escrow)
        require(escrow.formatVersion == CORE_ESCROW_FORMAT_VERSION) { "Unsupported player escrow format" }
        val state = PlayerSnapshot.fromCore(coreCodec.decode(escrow.coreEnvelope()), player.world)
        return StoredPlayerSnapshot(state, escrow)
    }

    /** Must be called after the exact snapshot was applied, verified, and saved on the primary thread. */
    fun retain(stored: StoredPlayerSnapshot): CompletableFuture<Unit> {
        val playerId = stored.escrow.playerId.value
        val current = pending[playerId]
        if (current == null) return CompletableFuture.completedFuture(Unit)
        if (current != stored.escrow) {
            return CompletableFuture.failedFuture(
                IllegalStateException("A different player escrow replaced the restored snapshot"),
            )
        }
        val archival =
            retentions.computeIfAbsent(playerId) {
                runCatching {
                    recoveryWorkflow.restoreThenAcknowledge(stored.escrow) { committed ->
                        CompletableFuture.completedFuture(stored.copy(escrow = committed))
                    }.thenApply { completion ->
                        check(completion !is DurableRecoveryCompletion.ContentMismatch) {
                            "A different player escrow replaced the restored snapshot"
                        }
                        check(pending.remove(playerId, stored.escrow)) {
                            "Pending escrow changed before archival completed"
                        }
                        Unit
                    }
                }.getOrElse { failure -> CompletableFuture.failedFuture(failure) }
            }
        archival.whenComplete { _, _ -> retentions.remove(playerId, archival) }
        return archival
    }

    fun purgeExpired(): CompletableFuture<Int> {
        if (!purgeInFlight.compareAndSet(false, true)) return CompletableFuture.completedFuture(0)
        val purge =
            runCatching { repository.purgeRetained(clock.instant()) }
                .getOrElse { failure -> CompletableFuture.failedFuture(failure) }
        purge.whenComplete { _, _ -> purgeInFlight.set(false) }
        return purge
    }

    /**
     * Waits only for archival operations that were already started after an
     * exact state apply/save. A timeout never discards the active recovery row.
     */
    fun awaitRetentions(timeout: Duration): RetentionDrainReport {
        require(!timeout.isNegative) { "Retention drain timeout cannot be negative" }
        val observed = retentions.values.toSet()
        val deadline = System.nanoTime() + timeout.toNanos()
        var acknowledged = 0
        var failed = 0
        var timedOut = 0
        observed.forEach { retention ->
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0L) {
                timedOut++
                return@forEach
            }
            try {
                retention.get(remaining, TimeUnit.NANOSECONDS)
                acknowledged++
            } catch (_: TimeoutException) {
                timedOut++
            } catch (_: ExecutionException) {
                failed++
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                timedOut++
            }
        }
        return RetentionDrainReport(observed.size, acknowledged, failed, timedOut)
    }

    private fun reconcileUnknownSave(
        expected: List<PlayerStateEscrow>,
        originalFailure: Throwable,
        emptyConfirmations: Int = 0,
    ): CompletableFuture<Unit> {
        require(expected.isNotEmpty()) { "Expected escrow set cannot be empty" }
        val lookups = expected.map { repository.findPending(it.playerId) }
        return CompletableFuture.allOf(*lookups.toTypedArray())
            .thenApply { lookups.map(CompletableFuture<PlayerStateEscrow?>::join) }
            .handle { actual, lookupFailure ->
                if (lookupFailure != null) {
                    return@handle retryReconciliation(expected, originalFailure, emptyConfirmations)
                }
                val committed = requireNotNull(actual)
                val exact = committed.zip(expected).all { (found, wanted) -> found?.sameContent(wanted) == true }
                val allAbsent = committed.all { it == null }
                val mismatch = committed.zip(expected).any { (found, wanted) -> found != null && !found.sameContent(wanted) }
                when {
                    exact ->
                        CompletableFuture.completedFuture(Unit)

                    allAbsent && emptyConfirmations + 1 >= EMPTY_CONFIRMATIONS_REQUIRED ->
                        CompletableFuture.failedFuture(
                            IllegalStateException("MySQL confirmed that the player state set was not committed", originalFailure),
                        )

                    allAbsent ->
                        retryReconciliation(expected, originalFailure, emptyConfirmations + 1)

                    mismatch ->
                        CompletableFuture.failedFuture(
                            IllegalStateException("A participant already has a different recovery snapshot", originalFailure),
                        )

                    else -> retryReconciliation(expected, originalFailure, emptyConfirmations = 0)
                }
            }.thenCompose { it }
    }

    private fun reconcileUnknownSave(
        expected: PlayerStateEscrow,
        originalFailure: Throwable,
        emptyConfirmations: Int = 0,
    ): CompletableFuture<Unit> =
        repository.findPending(expected.playerId)
            .handle { actual, lookupFailure ->
                when {
                    lookupFailure != null -> retryReconciliation(expected, originalFailure, emptyConfirmations)
                    actual?.sameContent(expected) == true -> CompletableFuture.completedFuture(Unit)
                    actual == null && emptyConfirmations + 1 >= EMPTY_CONFIRMATIONS_REQUIRED ->
                        CompletableFuture.failedFuture(
                            IllegalStateException("MySQL confirmed that the player state was not committed", originalFailure),
                        )
                    actual == null -> retryReconciliation(expected, originalFailure, emptyConfirmations + 1)
                    else ->
                        CompletableFuture.failedFuture(
                            IllegalStateException("The player already has a different recovery snapshot", originalFailure),
                        )
                }
            }.thenCompose { it }

    private fun retryReconciliation(
        expected: List<PlayerStateEscrow>,
        originalFailure: Throwable,
        emptyConfirmations: Int,
    ): CompletableFuture<Unit> {
        if (!plugin.isEnabled) {
            return CompletableFuture.failedFuture(
                IllegalStateException("Plugin stopped before the unknown MySQL save outcome was reconciled", originalFailure),
            )
        }
        return CompletableFuture.runAsync(
            {},
            CompletableFuture.delayedExecutor(reconciliationDelay.toMillis(), TimeUnit.MILLISECONDS),
        ).thenCompose { reconcileUnknownSave(expected, originalFailure, emptyConfirmations) }
    }

    private fun retryReconciliation(
        expected: PlayerStateEscrow,
        originalFailure: Throwable,
        emptyConfirmations: Int,
    ): CompletableFuture<Unit> {
        if (!plugin.isEnabled) {
            return CompletableFuture.failedFuture(
                IllegalStateException("Plugin stopped before the unknown MySQL save outcome was reconciled", originalFailure),
            )
        }
        return CompletableFuture.runAsync(
            {},
            CompletableFuture.delayedExecutor(reconciliationDelay.toMillis(), TimeUnit.MILLISECONDS),
        ).thenCompose { reconcileUnknownSave(expected, originalFailure, emptyConfirmations) }
    }

    private fun captureAsync(matchId: MatchId, player: Player, inventoryReplaced: Boolean): CompletableFuture<StoredPlayerSnapshot> {
        val playerId = player.uniqueId
        val capture = {
            check(!isPending(playerId)) { "Player $playerId already has pending recovery state" }
            check(player.isOnline) { "Player left before escrow capture" }
            val snapshot = PlayerSnapshot.capture(player, clock.millis().coerceAtLeast(1L))
            snapshot to coreCodec.encodePayload(snapshot.core)
        }
        val native = nativeWork?.call({ plugin.isEnabled }, capture)
            ?: runCatching { CompletableFuture.completedFuture(capture()) }.getOrElse { CompletableFuture.failedFuture(it) }
        return native.thenApplyAsync({ (snapshot, payload) ->
            val escrow = PlayerStateEscrow(PlayerId(playerId), matchId, serverId, CORE_ESCROW_FORMAT_VERSION,
                inventoryReplaced, payload, sha256(payload), clock.instant())
            StoredPlayerSnapshot(snapshot, escrow)
        }, worker)
    }

    fun drainRetentions(): CompletableFuture<Unit> =
        CompletableFuture.allOf(*retentions.values.toTypedArray()).thenApply { Unit }

    private fun verifyChecksum(escrow: PlayerStateEscrow) {
        require(MessageDigest.isEqual(sha256(escrow.payload), escrow.checksum)) {
            "Stored player state checksum mismatch for ${escrow.playerId}"
        }
    }

    private fun PlayerStateEscrow.coreEnvelope(): PaperPlayerStateEnvelope =
        PaperPlayerStateEnvelope(
            formatVersion = PaperPlayerStateSnapshot.CURRENT_FORMAT_VERSION,
            payloadBase64 = Base64.getEncoder().encodeToString(payload),
            sha256 = HexFormat.of().formatHex(checksum),
        )

    private fun sha256(payload: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(payload)

    private fun Throwable.unwrapCompletion(): Throwable {
        var current = this
        while ((current is CompletionException || current is ExecutionException) && current.cause != null) {
            current = requireNotNull(current.cause)
        }
        return current
    }

    companion object {
        const val MAX_ESCROW_PAYLOAD_BYTES = 8 * 1024 * 1024
        // A lost COMMIT response can race a fresh connection. Require an
        // immediate read plus six delayed confirmations (30 seconds total)
        // before declaring the atomic participant set absent and releasing the players.
        const val EMPTY_CONFIRMATIONS_REQUIRED = 7
        const val CORE_ESCROW_FORMAT_VERSION = 2
    }
}
