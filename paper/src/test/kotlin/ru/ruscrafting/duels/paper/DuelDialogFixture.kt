package ru.ruscrafting.duels.paper

import io.mockk.every
import io.mockk.mockk
import io.papermc.paper.connection.PlayerGameConnection
import io.papermc.paper.dialog.DialogResponseView
import net.kyori.adventure.key.Key
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.entity.Player
import org.bukkit.event.HandlerList
import ru.arc.paper.menu.PaperDialogActionId
import ru.arc.paper.menu.PaperDialogRuntime
import ru.arc.paper.menu.PaperDialogScreen
import java.util.UUID

/** MockBukkit cannot build native Paper dialogs. Replace only the final packet presenter. */
internal class DuelDialogFixture(private val runtime: PaperDialogRuntime) {
    constructor(plugin: ArcDuelsPlugin) : this(
        HandlerList.getRegisteredListeners(plugin).map { it.listener }.filterIsInstance<PaperDialogRuntime>().distinct().single(),
    )
    constructor(gui: DuelGuiService) : this(
        DuelGuiService::class.java.getDeclaredField("dialogs").apply { isAccessible = true }.get(gui) as PaperDialogRuntime,
    )

    lateinit var screen: PaperDialogScreen
        private set
    private lateinit var registration: Any
    private val presentations = mutableMapOf<UUID, Pair<PaperDialogScreen, Any>>()
    var shows = 0
        private set

    init {
        val capture: (Player, PaperDialogScreen, Any) -> Unit = { player, value, session ->
            presentations[player.uniqueId] = value to session
            screen = value
            registration = session
            shows++
        }
        PaperDialogRuntime::class.java.getDeclaredField("presenter").apply { isAccessible = true }.set(runtime, capture)
    }

    // Core's test presenter and its registration are Kotlin-internal. Keep reflection
    // confined to this fixture, including the JVM-mangled inline ActionId accessor.
    fun current(player: Player): PaperDialogScreen? =
        presentations[player.uniqueId]?.first?.takeIf { runtime.ownsCurrentVisit(player) }

    fun key(player: Player, id: String): String = key(id, presentations.getValue(player.uniqueId).second)

    fun key(id: String, registration: Any = this.registration): String =
        registration.javaClass.methods.single { it.name.startsWith("key-") }.invoke(registration, id) as String

    fun registered(id: String, registration: Any = this.registration): Boolean {
        val actions = registration.javaClass.getDeclaredField("actions").apply { isAccessible = true }
            .get(registration) as Map<*, *>
        return PaperDialogActionId.of(id) in actions
    }

    fun click(player: Player, id: String, inputs: Map<String, String> = emptyMap()) {
        val current = checkNotNull(current(player)) { "No dialog for ${player.name}" }
        check(registered(id, presentations.getValue(player.uniqueId).second)) { "No registered $id on ${current.id}" }
        dispatch(player, key(player, id), inputs)
    }

    fun dispatch(player: Player, key: String, inputs: Map<String, String> = emptyMap()) {
        val response = if (inputs.isEmpty()) null else mockk<DialogResponseView> {
            every { getText(any()) } answers { inputs[firstArg()] }
        }
        val connection = mockk<PlayerGameConnection> { every { this@mockk.player } returns player }
        runtime.onCustomClick(mockk {
            every { commonConnection } returns connection
            every { identifier } returns Key.key(key)
            every { dialogResponseView } returns response
        })
    }

    fun label(id: String) = screen.buttons.single { it.id.value == id }.label.caption()
}

internal fun Component.caption(): String = PlainTextComponentSerializer.plainText().serialize(this).codePoints()
    .filter { Character.getType(it) != Character.PRIVATE_USE.toInt() }
    .toArray().let { String(it, 0, it.size) }
