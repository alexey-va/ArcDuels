package ru.ruscrafting.duels.paper

import net.kyori.adventure.key.Key
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.JoinConfiguration
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.ShadowColor
import net.kyori.adventure.text.format.TextDecoration
import org.bukkit.entity.Player
import ru.arc.paper.menu.DialogDecoration
import ru.arc.paper.menu.DialogHeading
import ru.arc.paper.menu.DialogTables
import ru.arc.paper.menu.DialogTextLayout
import ru.arc.paper.menu.PaperDialogActionId
import ru.arc.paper.menu.PaperDialogBody
import ru.arc.paper.menu.PaperDialogButton
import ru.arc.paper.menu.PaperDialogClickContext
import ru.arc.paper.menu.PaperDialogTextInput
import ru.arc.paper.menu.PaperDialogRuntime
import ru.arc.paper.menu.PaperDialogScreen

/** One player's localized native widgets. Core owns the visit, footer action and click nonce. */
internal class DuelDialogView(
    private val player: Player,
    private val locales: LocaleService,
    private val dialogs: PaperDialogRuntime,
    private val mayAct: () -> Boolean = { true },
) {
    fun text(key: String, vararg values: LocaleValue): Component =
        locales.component(player, "dialog.$key", *values).decoration(TextDecoration.ITALIC, false)

    fun panel(vararg lines: Component): PaperDialogBody =
        DialogTables.filledBody(lines.map { listOf(it) }, null, 296, listOf(1), DialogTables.PanelSkin.NAVY)

    fun facts(vararg entries: Pair<Component, Component>): PaperDialogBody =
        DialogTables.factsBody(entries.toList(), DialogTables.FactsLayout.ROWS,
            DialogTables.PanelSpec(DialogTables.PanelSkin.NAVY, 296, 1, true))

    fun kitLabel(kit: DuelKit): Component = kit.localizedName(player, locales)
        .decoration(TextDecoration.ITALIC, false)

    private fun kitDescription(kit: DuelKit): List<Component> {
        val key = "kit.${kit.id.value}.description"
        return if (locales.hasKey(locales.language(player), key)) locales.lines(player, key) else emptyList()
    }

    fun kitTip(kit: DuelKit): Component = Component.join(JoinConfiguration.newlines(),
        listOf(kitLabel(kit)) + kitDescription(kit) + kit.contentLore(player, locales))
        .decoration(TextDecoration.ITALIC, false)

    fun kitBody(kit: DuelKit): List<PaperDialogBody> = buildList {
        val notes = kitDescription(kit)
        if (notes.isNotEmpty()) add(panel(*notes.toTypedArray()))
        val contents = kit.contentLore(player, locales).dropWhile { it == Component.empty() }
        if (contents.isNotEmpty()) {
            // Item and enchantment names resolve on the client in the player's game language.
            add(PaperDialogBody(Component.join(JoinConfiguration.newlines(), contents)
                .decoration(TextDecoration.ITALIC, false), 296))
        }
    }

    fun kitIcon(kit: DuelKit): Int = when (kit.id.value) {
        "archer", "crossbow" -> 0xE5C0
        "axe", "berserker" -> 0x1FA93
        "rod" -> 0xE504
        "boxing" -> 0xE50B
        "sumo", "knockback" -> 0xE5C5
        "tank" -> 0xE5B3
        "uhc" -> 0xE5C6
        "magic" -> 0x10A022
        "mace" -> 0xE51B
        "trident" -> 0xE510
        else -> 0xE18B
    }

    fun hasAccess(): Boolean {
        if (player.checkDuelAccess(locales) && mayAct()) return true
        dialogs.close(player)
        return false
    }

    fun action(
        id: String,
        icon: Int,
        label: Component = text("actions.$id"),
        tip: Component = Component.empty(),
        width: Int = COLUMN,
        onClick: (PaperDialogClickContext) -> Unit,
    ): PaperDialogButton {
        val caption = label.colorIfAbsent(NamedTextColor.WHITE).decoration(TextDecoration.ITALIC, false)
        val frame = when (id) {
            "challenge" -> duelFrame
            "multiplayer" -> groupFrame
            "send", "accept", "invite", "apply", "submit" -> confirmFrame
            "decline", "delete" -> dangerFrame
            else -> null
        }
        val decorated = theme.iconButtonLabel(caption, width, icon, frame, iconOnRight = id == "next") ?: caption
        return PaperDialogButton(PaperDialogActionId.of(id), decorated, tip, width) {
            if (hasAccess()) onClick(it)
        }
    }

    /** Keep partial content rows and the pagination row distinct, even on the last page. */
    fun MutableList<PaperDialogButton>.page(page: PageWindow<*>, navigate: (Int) -> Unit) {
        if (!page.hasPrevious && !page.hasNext) return
        if (size % 2 != 0) add(landscape("fill_content"))
        if (page.hasPrevious) add(action("previous", 0xF9063, text("page-previous")) { navigate(page.index - 1) })
        else add(landscape("fill_start"))
        if (page.hasNext) add(action("next", 0xF9064, text("page-next")) { navigate(page.index + 1) })
    }

    fun title(key: String, page: PageWindow<*>): Component {
        val title = text("titles.$key")
        return if (page.totalPages == 1) title else title.append(text("page",
            LocaleService.text("page", page.index + 1), LocaleService.text("pages", page.totalPages)))
    }

    fun show(
        id: String,
        title: Component = text("titles.$id"),
        body: List<PaperDialogBody> = emptyList(),
        buttons: List<PaperDialogButton> = emptyList(),
        columns: Int = 2,
        reopen: (() -> Unit)? = null,
        onDismiss: () -> Unit = {},
        inputs: List<PaperDialogTextInput> = emptyList(),
    ) {
        // The native warning occupies 30 px to the right of the title on 26.3.
        val face = sequenceOf(DialogHeading.H2, DialogHeading.H3).map { it.apply(title) }
            .firstOrNull { (DialogTextLayout.naturalWidth(it) ?: Int.MAX_VALUE) <= 236 } ?: title
        val width = DialogTextLayout.naturalWidth(face)
        val heading = if (width != null && width in 1..128) {
            theme.headingBody(face, minOf(width + 152, 248), DialogDecoration.HeadingStyle.DIAMOND).text
        } else face
        val screen = PaperDialogScreen(
            id = "duels.$id", title = DialogTextLayout.spacing.padding(30).append(heading), externalTitle = title,
            body = body, columns = columns, inputs = inputs,
            buttons = if (columns == 2 && buttons.size % 2 == 1) buttons + landscape("fill_end") else buttons,
        )
        // Every Duel screen declares an explicit footer. Escape invokes that same native action,
        // so Back must keep real history even when the preference for automatic footers is Close.
        val back = dialogs.willReturnAfterShow(player, screen, closeOnEscape = false)
        val label = text(if (back) "back" else "close")
        val footer = PaperDialogButton(
            PaperDialogActionId.of("exit"),
            if (back) theme.iconButtonLabel(label, 200, 0xF9063, backFrame) ?: label else label,
            label, 200, closeDialogBeforeAction = !back,
        ) {}
        dialogs.openInFlow(player, screen.copy(exitButton = footer), reopen, onDismiss,
            closeOnEscape = footer.closeDialogBeforeAction)
    }

    fun landscape(id: String): PaperDialogButton =
        PaperDialogButton.decoration(PaperDialogActionId.of(id), village, COLUMN)

    private companion object {
        const val COLUMN = 143
        val theme = DialogDecoration.library()
        fun frame(base: Int) = DialogDecoration.ButtonFrame(
            DialogDecoration.Glyph(base, 16), DialogDecoration.Glyph(base + 1, 17), DialogDecoration.Glyph(base + 3, 15),
        )
        val duelFrame = frame(0xF9020)
        val groupFrame = frame(0xF902C)
        val confirmFrame = frame(0xF9000)
        val dangerFrame = frame(0xF9044)
        val backFrame = frame(0xF9050)

        // Exact 143px /privat crop and masks from ARC's DialogVillageFiller.compact.
        val village: Component = theme.buttonLabel(COLUMN) {
            val bottom = Component.text(Character.toString(0xF2003), NamedTextColor.BLACK).font(Key.key("arc:pylon"))
            val matte = Component.text(Character.toString(0xF5015), NamedTextColor.BLACK).font(Key.key("arc:skills"))
            at(-2, bottom, 87)
            at(55, bottom, 87)
            at(-2, matte, 142)
            at(0, matte, 142)
            at(-1, DialogDecoration.Glyph(0xF9091, 142))
        }.shadowColor(ShadowColor.none())
    }
}
