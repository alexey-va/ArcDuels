package ru.ruscrafting.duels.paper

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.TextColor
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack

internal fun DuelKit.localizedName(player: Player, locales: LocaleService): Component {
    val key = "kit.${id.value}.name"
    return if (locales.hasKey(locales.language(player), key)) locales.component(player, key) else displayName
}

/** Builds the visible kit manifest from the exact runtime stacks to prevent config/lore drift. */
internal fun DuelKit.contentLore(player: Player, locales: LocaleService): List<Component> =
    buildList {
        val stacks = contents()
        if (stacks.isEmpty()) return@buildList
        add(Component.empty())
        add(locales.component(player, "menu.kits.contents"))
        stacks.forEach { stack -> add(stack.contentLine(player, locales)) }
    }

private fun DuelKit.contents(): List<ItemStack> =
    buildList {
        items.toSortedMap().values.forEach { add(it) }
        offhand?.let(::add)
        helmet?.let(::add)
        chestplate?.let(::add)
        leggings?.let(::add)
        boots?.let(::add)
    }

private fun ItemStack.contentLine(player: Player, locales: LocaleService): Component {
    var line = Component.text("• ", TextColor.color(0xE8DFD2))
        .append(itemMeta.displayName() ?: Component.translatable(type.translationKey()).color(TextColor.color(0xE8DFD2)))
    if (amount > 1) line = line.append(Component.text(" ×$amount", NamedTextColor.WHITE))
    if (enchantments.isNotEmpty()) {
        line = line.append(Component.text("  ", TextColor.color(0xE8DFD2)))
        enchantments.entries.sortedBy { it.key.key.asString() }.forEachIndexed { index, (enchantment, level) ->
            if (index > 0) line = line.append(Component.text(", ", TextColor.color(0xE8DFD2)))
            line = line.append(enchantment.displayName(level).color(TextColor.color(0x86DCF1)))
        }
    }
    if (itemMeta.isUnbreakable) {
        line = line.append(Component.text("  ·  ", TextColor.color(0xE8DFD2)))
            .append(locales.component(player, "menu.kits.unbreakable"))
    }
    return line
}
