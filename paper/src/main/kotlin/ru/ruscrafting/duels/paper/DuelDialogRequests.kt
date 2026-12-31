package ru.ruscrafting.duels.paper

import org.bukkit.Bukkit
import org.bukkit.entity.Player
import org.bukkit.plugin.java.JavaPlugin
import ru.arc.core.BukkitTaskScheduler
import ru.arc.core.LifecycleTaskScope
import ru.arc.paper.menu.PaperDialogBody
import ru.arc.paper.menu.PaperDialogRuntime
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Owns only the visible response. Dismissing a visit never cancels or repeats an accepted write. */
internal class DuelDialogRequests(plugin: JavaPlugin, private val dialogs: PaperDialogRuntime) : AutoCloseable {
    private val logger = plugin.logger
    private val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
    private val latest = LatestRequestTracker()

    fun invalidate(player: Player) = latest.invalidate(player.uniqueId)

    fun <T> load(
        player: Player,
        ui: DuelDialogView,
        id: String,
        read: () -> CompletableFuture<T>,
        retry: () -> Unit,
        render: (T) -> Unit,
    ) {
        val generation = tasks.token()
        val token = latest.begin(player.uniqueId)
        val message = if (id == "presets") "presets" else "results"
        ui.show(id, body = listOf(PaperDialogBody(ui.text("$message.loading"), 296)),
            onDismiss = { invalidate(player) })
        val result = try { read() } catch (failure: Exception) { CompletableFuture.failedFuture(failure) }
        result.whenComplete { value, failure ->
            fun finish() {
                if (!player.isOnline || !latest.isCurrent(player.uniqueId, token) || !dialogs.ownsCurrentVisit(player)) return
                invalidate(player)
                if (!ui.hasAccess()) return
                if (failure == null) {
                    try {
                        render(value)
                        return
                    } catch (error: Exception) {
                        logger.log(java.util.logging.Level.WARNING, "Could not render duels.$id", error)
                    }
                }
                ui.show(id, body = listOf(PaperDialogBody(ui.text("$message.error"), 296)),
                    buttons = listOf(ui.action("retry", 0xF9072, width = 200) { retry() }), columns = 1)
            }
            if (Bukkit.isPrimaryThread()) {
                if (tasks.isCurrent(generation)) finish()
            } else tasks.runSync(generation) { finish() }
        }
    }

    override fun close() = tasks.close()
}

internal class LatestRequestTracker {
    private val sequence = AtomicLong()
    private val current = ConcurrentHashMap<UUID, Long>()

    fun begin(playerId: UUID): Long = sequence.incrementAndGet().also { current[playerId] = it }

    fun isCurrent(playerId: UUID, request: Long): Boolean = current[playerId] == request

    fun invalidate(playerId: UUID) {
        current.remove(playerId)
    }
}
