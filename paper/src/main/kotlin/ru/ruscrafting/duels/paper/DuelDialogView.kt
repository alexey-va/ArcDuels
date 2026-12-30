package ru.ruscrafting.duels.paper

import net.kyori.adventure.key.Key
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.ShadowColor
import net.kyori.adventure.text.format.TextDecoration
import org.bukkit.entity.Player
import ru.arc.paper.menu.DialogDecoration
import ru.arc.paper.menu.DialogTables
import ru.arc.paper.menu.DialogTextLayout
import ru.arc.paper.menu.PaperDialogActionId
import ru.arc.paper.menu.PaperDialogBody
import ru.arc.paper.menu.PaperDialogButton
import ru.arc.paper.menu.PaperDialogRuntime
import ru.arc.paper.menu.PaperDialogScreen

/** One player's localized native widgets. Core owns the visit, footer action and click nonce. */
internal class DuelDialogView(
    private val player: Player,
    private val locales: LocaleService,
    private val dialogs: PaperDialogRuntime,
) {
    fun text(key: String, vararg values: LocaleValue): Component =
        locales.component(player, "dialog.$key", *values).decoration(TextDecoration.ITALIC, false)

    fun panel(vararg lines: Component): PaperDialogBody =
        DialogTables.filledBody(lines.map { listOf(it) }, null, 296, listOf(1), DialogTables.PanelSkin.NAVY)

    fun facts(vararg entries: Pair<Component, Component>): PaperDialogBody =
        DialogTables.factsBody(entries.toList(), DialogTables.FactsLayout.ROWS,
            DialogTables.PanelSpec(DialogTables.PanelSkin.NAVY, 296, 1, true))

    fun action(
        id: String,
        icon: Int,
        label: Component = text("actions.$id"),
        tip: Component = Component.empty(),
        width: Int = COLUMN,
        onClick: () -> Unit,
    ): PaperDialogButton {
        val caption = label.colorIfAbsent(NamedTextColor.WHITE).decoration(TextDecoration.ITALIC, false)
        val decorated = theme.iconButtonLabel(caption, width, icon, iconOnRight = id == "next") ?: caption
        return PaperDialogButton(PaperDialogActionId.of(id), decorated, tip, width) {
            if (player.checkDuelAccess(locales)) onClick() else dialogs.close(player)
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
    ) {
        val width = DialogTextLayout.naturalWidth(title)
        val heading = if (width != null && width in 1..128) {
            theme.headingBody(title, width + 152, DialogDecoration.HeadingStyle.DIAMOND).text
        } else title
        val screen = PaperDialogScreen(
            id = "duels.$id", title = heading, externalTitle = title,
            body = body, columns = columns,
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

    private companion object {
        const val COLUMN = 143
        val theme = DialogDecoration.library()
        val backFrame = DialogDecoration.ButtonFrame(
            DialogDecoration.Glyph(0xF9050, 16), DialogDecoration.Glyph(0xF9051, 17), DialogDecoration.Glyph(0xF9053, 15),
        )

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

        fun landscape(id: String): PaperDialogButton =
            PaperDialogButton.decoration(PaperDialogActionId.of(id), village, COLUMN)
    }
}
