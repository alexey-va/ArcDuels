package ru.ruscrafting.duels.paper

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.JoinConfiguration
import org.bukkit.entity.Player
import ru.arc.paper.menu.PaperDialogBody
import ru.arc.paper.menu.PaperDialogInputId
import ru.arc.paper.menu.PaperDialogTextInput
import ru.ruscrafting.duels.domain.ArenaSelection
import ru.ruscrafting.duels.domain.CombatModifiers
import ru.ruscrafting.duels.domain.DuelMode
import ru.ruscrafting.duels.domain.DuelObjectiveType
import ru.ruscrafting.duels.domain.DuelPreset
import ru.ruscrafting.duels.domain.DuelPresetRepository
import ru.ruscrafting.duels.domain.DuelRules
import ru.ruscrafting.duels.domain.KitId
import ru.ruscrafting.duels.domain.MAX_DUEL_PRESETS
import ru.ruscrafting.duels.domain.MAX_DUEL_STAKE_MINOR
import ru.ruscrafting.duels.domain.PlayerId
import ru.ruscrafting.duels.redis.ArenaChoice
import java.time.Instant

/**
 * One draft lives in a loadout visit and its children. Only the Paper thread updates it.
 * Back restores this visit's choices. A fresh command cannot inherit a stake or a target.
 */
internal class DuelSetupDialogs(
    private val player: Player,
    private val target: DuelTarget,
    private val kits: KitRegistry,
    private val presets: DuelPresetRepository,
    private val ui: DuelDialogView,
    private val requests: DuelDialogRequests,
    private val serverNames: ServerDisplayNames,
    private val arenaChoices: (DuelRules) -> List<ArenaChoice>,
    private val wagersAvailable: () -> Boolean,
    private val allowOwn: () -> Boolean,
    private val opponent: () -> DuelTarget?,
    private val onDismiss: () -> Unit,
    private val send: (DuelTarget, DuelRules, ArenaSelection?) -> Component?,
) {
    private val owner = PlayerId(player.uniqueId)
    private lateinit var rules: DuelRules
    private var arena: ArenaSelection? = null

    fun loadouts(objective: DuelObjectiveType, requestedPage: Int = 0): Unit = with(ui) {
        val fixed = when {
            objective.isHitRace -> "boxing"
            objective == DuelObjectiveType.SUMO -> "sumo"
            else -> null
        }
        val choices = kits.all().filter { fixed == null || it.id.value == fixed }
        val own = fixed == null && allowOwn()
        val page = pageWindow(choices, requestedPage, if (own) KITS_PER_PAGE - 1 else KITS_PER_PAGE)
        val actions = buildList {
            if (own) {
                add(action("own", 0x10A01E, text("setup.own"), text("setup.own-tip")) {
                    select(objective, null)
                })
            }
            page.items.forEachIndexed { index, kit ->
                add(action("kit_$index", kitIcon(kit), kitLabel(kit), kitTip(kit)) { select(objective, kit.id) })
            }
            page(page) { loadouts(objective, it) }
        }
        val body = if (actions.isEmpty()) text("setup.missing-kit") else text("setup.opponent",
            LocaleService.text("player", target.name), LocaleService.component("mode", text("modes.${objective.key}.name")))
        show("loadouts", title("loadouts", page), listOf(PaperDialogBody(body, 296)), actions,
            reopen = { loadouts(objective, page.index) }, onDismiss = onDismiss)
    }

    private fun select(objective: DuelObjectiveType, kit: KitId?) {
        if (::rules.isInitialized && rules.objective == objective && rules.kitId == kit) return summary()
        val modifiers = when {
            objective == DuelObjectiveType.SUMO -> CombatModifiers(false, false, false, false, suddenDeathAfterSeconds = 180)
            objective.isHitRace -> CombatModifiers(false, false, false, false)
            else -> CombatModifiers(naturalRegeneration = kit?.value != "uhc")
        }
        rules = DuelRules(if (kit == null) DuelMode.OWN_INVENTORY else DuelMode.KIT, kit,
            objective = objective, modifiers = modifiers)
        arena = null
        summary()
    }

    private fun usable(loadout: DuelRules): Boolean = loadout.kitId?.let(kits::contains) ?: allowOwn()

    private fun arenaName(selection: ArenaSelection?, forRules: DuelRules): Component {
        if (selection == null) return ui.text("setup.auto")
        val name = arenaChoices(forRules).firstOrNull { it.selection == selection }?.displayName ?: selection.arenaId.value
        return ui.text("setup.location", LocaleService.text("arena", name),
            LocaleService.component("server", serverNames.display(selection.serverId)))
    }

    private fun terms(forRules: DuelRules, selection: ArenaSelection?): List<Component> = with(ui) {
        val loadout = forRules.kitId?.let { id ->
            if (kits.contains(id)) kitLabel(kits.get(id)) else Component.text(id.value)
        } ?: text("setup.own-name")
        buildList {
            add(text("setup.terms", LocaleService.component("mode", text("modes.${forRules.objective.key}.name")),
                LocaleService.component("kit", loadout)))
            add(text("setup.arena", LocaleService.component("arena", arenaName(selection, forRules))))
            if (forRules.stakeMinor > 0) {
                add(text("setup.paid", LocaleService.component("stake", wagerAmountComponent(forRules.stakeMinor)),
                    LocaleService.component("pot", wagerAmountComponent(forRules.stakeMinor * 2))))
            } else add(text("setup.free"))
        }
    }

    private fun summary(rejection: Component? = null): Unit = with(ui) {
        val current = opponent()
        val selected = arena
        val paid = rules.stakeMinor > 0
        val moneyReady = wagersAvailable()
        val issue = when {
            current == null -> "targets.changed"
            !usable(rules) -> "setup.missing-kit"
            selected != null && arenaChoices(rules).none { it.selection == selected } -> "setup.missing-arena"
            paid && !moneyReady -> "setup.unavailable"
            else -> null
        }
        val lines = terms(rules, selected).toMutableList()
        when {
            issue != null -> lines.add(text(issue))
            rejection != null -> lines.add(rejection)
            paid -> lines.add(text("setup.risk"))
        }
        val body = listOf(panel(*lines.toTypedArray()))
        val buttons = buildList {
            add(action("best_of", 0x10A023, text("setup.series", LocaleService.text("wins", rules.roundsToWin)),
                text("setup.series-tip")) {
                rules = rules.copy(bestOf = nextOf(rules.bestOf, 1, 3, 5))
                summary()
            })
            if (rules.mode == DuelMode.KIT) {
                add(action("ranked", 0x10A001, toggle("ranked", rules.ranked), text("setup.ranked-tip")) {
                    rules = rules.copy(ranked = !rules.ranked)
                    summary()
                })
            }
            add(action("combat", 0xF9069, text("setup.combat"), combatTip(rules)) { combat() })
            add(action("arenas", 0x10A004, text("setup.arenas"), arenaName(selected, rules)) { arenas() })
            add(action("presets", 0x10A01C, text("setup.presets")) { savedRules() })
            if (moneyReady) add(action("stake", 0x10A013, text("setup.stake"), text("setup.stake-tip")) { stake() })
            else if (paid) add(action("free", 0xF9072, text("setup.remove")) { setStake(0) })
            if (issue == null) {
                val offered = rules
                add(action("send", 0xF9073, text("setup.send"), combatTip(offered)) {
                    val live = opponent()
                    if (live == null || !usable(offered) || (paid && !wagersAvailable()) ||
                        (selected != null && arenaChoices(offered).none { it.selection == selected })) summary()
                    else send(live, offered, selected)?.let { if (hasAccess()) summary(it) }
                })
            } else add(action("retry", 0xF9072) { summary() })
        }
        show("rules", text("setup.versus", LocaleService.text("player", target.name)), body, buttons,
            reopen = { summary() })
    }

    private fun toggle(key: String, enabled: Boolean): Component = ui.text(
        if (enabled) "setup.enabled" else "setup.disabled", LocaleService.component("label", ui.text("setup.$key")),
    )

    private fun objectiveLimit(value: DuelRules): Component = with(value.modifiers) {
        when (value.objective) {
            DuelObjectiveType.BOXING -> ui.text("setup.hits", LocaleService.text("hits", boxingHitsToWin))
            DuelObjectiveType.COMBO -> ui.text("setup.combo", LocaleService.text("hits", comboHitsToWin))
            else -> ui.text("setup.wither", LocaleService.text("seconds", suddenDeathAfterSeconds))
        }
    }

    private fun combatTip(value: DuelRules): Component = Component.join(JoinConfiguration.newlines(), buildList {
        add(objectiveLimit(value))
        if (value.objective == DuelObjectiveType.KING_OF_THE_HILL) {
            add(ui.text("setup.capture", LocaleService.text("seconds", value.modifiers.kingOfTheHillCaptureSeconds)))
        }
        if (!value.objective.isHitRace) with(value.modifiers) {
            add(toggle("projectiles", projectiles))
            add(toggle("consumables", consumables))
            add(toggle("pearls", enderPearls))
            add(toggle("regeneration", naturalRegeneration))
        }
    })

    private fun combat(): Unit = with(ui) {
        val m = rules.modifiers
        val objective = rules.objective
        fun change(modifiers: CombatModifiers) {
            rules = rules.copy(modifiers = modifiers)
            combat()
        }
        val actions = buildList {
            add(action("limit", objective.icon, objectiveLimit(rules),
                text(if (objective.isHitRace) "modes.${objective.key}.tip" else "setup.wither-tip")) {
                change(when (objective) {
                    DuelObjectiveType.BOXING -> m.copy(boxingHitsToWin = nextOf(m.boxingHitsToWin, 50, 100, 200))
                    DuelObjectiveType.COMBO -> m.copy(comboHitsToWin = nextOf(m.comboHitsToWin, 5, 10, 15, 20))
                    else -> m.copy(suddenDeathAfterSeconds = nextOf(m.suddenDeathAfterSeconds, 60, 180, 300, 600))
                })
            })
            if (objective == DuelObjectiveType.KING_OF_THE_HILL) {
                add(action("capture", 0x10A012, text("setup.capture", LocaleService.text("seconds", m.kingOfTheHillCaptureSeconds)),
                    text("modes.koth.tip")) {
                    change(m.copy(kingOfTheHillCaptureSeconds = nextOf(m.kingOfTheHillCaptureSeconds, 10, 15, 30, 45)))
                })
            }
            if (!objective.isHitRace) {
                add(action("projectiles", 0xE5C0, toggle("projectiles", m.projectiles), text("setup.projectiles-tip")) {
                    change(m.copy(projectiles = !m.projectiles))
                })
                add(action("consumables", 0xE508, toggle("consumables", m.consumables), text("setup.consumables-tip")) {
                    change(m.copy(consumables = !m.consumables))
                })
                add(action("pearls", 0x10A01D, toggle("pearls", m.enderPearls)) { change(m.copy(enderPearls = !m.enderPearls)) })
                add(action("regen", 0xE5C6, toggle("regeneration", m.naturalRegeneration), text("setup.regen-tip")) {
                    change(m.copy(naturalRegeneration = !m.naturalRegeneration))
                })
            }
        }
        show("combat", body = listOf(panel(text("modes.${objective.key}.tip"),
            text(if (objective.isHitRace) "setup.locked" else "setup.toggle-tip"))), buttons = actions)
    }

    private fun arenas(requestedPage: Int = 0, changed: Boolean = false): Unit = with(ui) {
        val choices = pageWindow(arenaChoices(rules), requestedPage, 4)
        val buttons = buildList {
            add(action("auto", 0x10A011, if (arena == null) text("setup.auto-selected") else text("setup.auto"),
                text("setup.auto-tip"), width = 288) {
                arena = null
                summary()
            })
            choices.items.forEachIndexed { index, choice ->
                val label = text(if (choice.selection == arena) "setup.selected" else "setup.location",
                    LocaleService.text("arena", choice.displayName),
                    LocaleService.component("server", serverNames.display(choice.selection.serverId)))
                add(action("arena_$index", 0x10A004, label,
                    text(if (choice.available) "setup.available" else "setup.busy", LocaleService.text("count", choice.queuedPairs)),
                    width = 288) {
                    if (arenaChoices(rules).any { it.selection == choice.selection }) {
                        arena = choice.selection
                        summary()
                    } else arenas(choices.index, changed = true)
                })
            }
            if (choices.hasPrevious) add(action("previous", 0xF9063, width = 288) { arenas(choices.index - 1) })
            if (choices.hasNext) add(action("next", 0xF9064, width = 288) { arenas(choices.index + 1) })
        }
        val body = when {
            changed -> listOf(PaperDialogBody(text("setup.missing-arena"), 296))
            choices.items.isEmpty() -> listOf(PaperDialogBody(text("setup.no-arenas"), 296))
            else -> emptyList()
        }
        show("arenas", title("arenas", choices), body, buttons, columns = 1, reopen = { arenas(choices.index) })
    }

    private fun stake(initial: String = wagerAmountText(rules.stakeMinor), invalid: Boolean = false): Unit = with(ui) {
        val amount = PaperDialogInputId.of("amount")
        val maximum = LocaleService.component("maximum", wagerAmountComponent(MAX_DUEL_STAKE_MINOR))
        val body = buildList {
            add(panel(text("setup.range", maximum), text("setup.prize")))
            if (invalid) add(PaperDialogBody(text("setup.invalid"), 296))
        }
        val buttons = buildList {
            add(action("submit", 0xF9060, text("setup.set")) { click ->
                val raw = click.text(amount).orEmpty()
                val minor = parseDuelStakeMinor(raw)
                if (minor == null) stake(raw.take(INPUT_LENGTH), invalid = true)
                else if (minor > 0 && !wagersAvailable()) {
                    show("stake", body = listOf(PaperDialogBody(text("setup.unavailable"), 296)),
                        buttons = listOf(action("free", 0xF9072, text("setup.remove")) { setStake(0) }))
                } else setStake(minor)
            })
            if (rules.stakeMinor > 0) add(action("free", 0xF9072, text("setup.remove")) { setStake(0) })
        }
        show("stake", body = body, buttons = buttons, inputs = listOf(
            PaperDialogTextInput(amount, text("setup.amount"), initial, width = 288, maxLength = INPUT_LENGTH)))
    }

    private fun setStake(minor: Long) {
        rules = rules.copy(stakeMinor = minor)
        summary()
    }

    private fun savedRules(notice: Component? = null) {
        requests.load(player, ui, "presets", { presets.presets(owner) }, retry = { savedRules() }) { saved ->
            with(ui) {
                val bySlot = saved.associateBy(DuelPreset::slot)
                val buttons = (1..MAX_DUEL_PRESETS).map { slot ->
                    val existing = bySlot[slot]
                    val number = LocaleService.text("slot", slot)
                    if (existing == null) action("save_$slot", 0xF9065, text("presets.save", number), width = 288) {
                        changePreset(slot, null, delete = false)
                    } else action("preset_$slot", 0x10A01C, text("presets.entry", number,
                        LocaleService.component("mode", text("modes.${existing.rules.objective.key}.name"))),
                        combatTip(existing.rules), width = 288) { details(existing) }
                }
                show("presets", body = listOf(PaperDialogBody(notice ?: text("presets.hint"), 296)),
                    buttons = buttons, columns = 1, reopen = { savedRules() })
            }
        }
    }

    private fun details(preset: DuelPreset): Unit = with(ui) {
        val value = preset.rules
        val ready = usable(value)
        val missing = preset.arenaSelection != null && arenaChoices(value).none { it.selection == preset.arenaSelection }
        val body = buildList {
            add(panel(*(terms(value, preset.arenaSelection) +
                text("setup.series", LocaleService.text("wins", value.roundsToWin)) + toggle("ranked", value.ranked)).toTypedArray()))
            if (!ready || missing) add(PaperDialogBody(text(if (!ready) "setup.missing-kit" else "setup.missing-arena"), 296))
        }
        val actions = buildList {
            if (ready) add(action("apply", 0xF9060, text(if (missing) "presets.apply-auto" else "presets.apply"),
                combatTip(value), width = 240) {
                rules = value
                arena = if (missing) null else preset.arenaSelection
                summary()
            })
            add(action("replace", 0xF9065, text("presets.replace"), combatTip(rules), width = 240) {
                changePreset(preset.slot, preset, delete = false)
            })
            add(action("delete", 0xF9071, text("presets.delete"), width = 240) {
                changePreset(preset.slot, preset, delete = true)
            })
        }
        show("preset", text("presets.slot", LocaleService.text("slot", preset.slot)), body, actions, columns = 1)
    }

    /** Re-read on stale or failed operations. A retry must never repeat an uncertain save or deletion. */
    private fun changePreset(slot: Int, expected: DuelPreset?, delete: Boolean) {
        val replacement = if (delete) null else DuelPreset(owner, slot, rules, arena, Instant.now())
        requests.load(player, ui, "presets", {
            presets.compareAndSet(owner, slot, expected, replacement).thenApply { applied ->
                when {
                    !applied -> "changed"
                    delete -> "deleted"
                    else -> "saved"
                }
            }
        }, retry = { savedRules() }) { notice -> savedRules(ui.text("presets.$notice", LocaleService.text("slot", slot))) }
    }

    private fun nextOf(current: Int, vararg values: Int): Int = values[(values.indexOf(current) + 1) % values.size]

    private companion object {
        const val INPUT_LENGTH = 32
    }
}
