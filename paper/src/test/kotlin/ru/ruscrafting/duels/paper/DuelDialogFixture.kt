package ru.ruscrafting.duels.paper

import io.mockk.every
import io.mockk.mockk
import io.papermc.paper.connection.PlayerGameConnection
import net.kyori.adventure.key.Key
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.entity.Player
import org.bukkit.event.HandlerList
import ru.arc.paper.menu.PaperDialogActionId
import ru.arc.paper.menu.PaperDialogRuntime
import ru.arc.paper.menu.PaperDialogScreen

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
    var shows = 0
        private set

    init {
        val capture: (Player, PaperDialogScreen, Any) -> Unit = { _, value, session ->
            screen = value
            registration = session
            shows++
        }
        PaperDialogRuntime::class.java.getDeclaredField("presenter").apply { isAccessible = true }.set(runtime, capture)
    }

    // Core's test presenter and its registration are Kotlin-internal. Keep reflection
    // confined to this fixture, including the JVM-mangled inline ActionId accessor.
    fun key(id: String): String = registration.javaClass.methods.single { it.name.startsWith("key-") }
        .invoke(registration, id) as String

    fun registered(id: String): Boolean {
        val actions = registration.javaClass.getDeclaredField("actions").apply { isAccessible = true }
            .get(registration) as Map<*, *>
        return PaperDialogActionId.of(id) in actions
    }

    fun click(player: Player, id: String) {
        check(registered(id)) { "No registered $id on ${screen.id}" }
        dispatch(player, key(id))
    }

    fun dispatch(player: Player, key: String) {
        val connection = mockk<PlayerGameConnection> { every { this@mockk.player } returns player }
        runtime.onCustomClick(mockk {
            every { commonConnection } returns connection
            every { identifier } returns Key.key(key)
            every { dialogResponseView } returns null
        })
    }

    fun label(id: String) = screen.buttons.single { it.id.value == id }.label.caption()
}

internal fun Component.caption(): String = PlainTextComponentSerializer.plainText().serialize(this).codePoints()
    .filter { Character.getType(it) != Character.PRIVATE_USE.toInt() }
    .toArray().let { String(it, 0, it.size) }
