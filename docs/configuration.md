# Configuration

## Coin stakes

In a 1v1 challenge, the stake control on the rules screen accepts an amount
from 0.01 to 1,000,000 coins per participant; zero keeps the duel free. Both
the sender's confirmation and the recipient's offer show the stake and the
full-series pot. Presets and rematches preserve the accepted amount.

Stakes require MySQL and the optional RedisEconomy provider's enabled `vault`
currency with zero transaction tax. Premium tokens are never used. The arena
backend confirms both withdrawals before starting the match. A persisted series
winner receives both stakes, including a forfeit or disconnect result. A
cancelled preparation or match without a recorded winner refunds confirmed
withdrawals. Existing free challenges retain wire version 5; staked offers use
version 6 and older backends reject them. Deliver the upgrade to every arena
and origin backend before using network stakes.

Schema migration 10 adds `arcduels_wagers` and `arcduels_wager_legs`, plus stake
terms on history and presets. Every provider attempt has a committed `CALLING`
record before it executes. On startup, incomplete holds resume a persisted
payout/refund decision or use recorded match history to choose the winner;
otherwise they refund. An interrupted or unconfirmed provider call enters
`RECONCILIATION` and is never repeated automatically. Its receipt and bounded
error log retain the match and leg identity for operator reconciliation. Do not
delete or reset those records to retry a payment.

The adapter checks the RedisEconomy cache and an actual Redis read before and
after a mutation; a Vault success response alone does not confirm the write.
Only the bounded cached recheck and native provider mutation run on Paper's
owning thread. Network reads and persistence confirmation run on the worker.
If shutdown cancels a queued call before it enters the provider, its known
unattempted credit remains deferred in the journal for the next startup; an
uncertain attempted call is quarantined instead. Shutdown never waits on a
queued Paper callback.
The used UUID API descriptors were verified against the exact deployed
RedisEconomy 4.5.13 JAR (SHA-256
`136017b02c9fbe316162445c548c60ab58ba1feaf92737de1d698ca08670bcaf`)
and the compile-time 4.5.12 API. Provider transaction logging is asynchronous
and is separate from the ArcDuels escrow receipt.
RedisEconomy's native balance mutation has no atomic cross-backend primitive;
owning-thread dispatch serializes ordinary local Vault callers only. The journal
prevents ArcDuels from replaying uncertain payments; it cannot supply atomicity
for unrelated concurrent provider/cloud writers.

## Runtime profiles

The plugin boots with MySQL disabled by default so a fresh installation cannot
write to an unintended database. Commands and configuration remain available,
but matches are fail-closed until `mysql.enabled` is true.

MySQL is mandatory for gameplay. Before a player leaves their origin backend,
ArcDuels captures that backend's complete state on the Paper thread, commits an
origin-owned row, reads the committed bytes back, and checks SHA-256. The proxy
transfer is not requested until that exact row is durable. Same-server matches
still commit both snapshots atomically before the first arena teleport. If any
step fails, the arena is released and the duel never starts.
Startup is fail-closed when MySQL is enabled but the pool or checksum-protected
schema migrations cannot be prepared. Match result writes are also fail-closed
and retry by match id, so an unknown network outcome cannot double-count a win.

RusCrafting uses the shared `common` database. ArcDuels owns only namespaced
`arcduels_*` tables, including `arcduels_schema_history`. Operators provision
the database and account; plugin startup creates and migrates every table
automatically. No administrator should run ArcDuels table DDL by hand.

Enable `redis.enabled` for the network player picker, cross-server challenges,
live arena routing, win announcements, and leaderboard invalidation. ProxyARC's
authenticated `arc.proxy_player_list` snapshot is the authoritative online
directory; entries expire locally when the proxy heartbeat becomes stale.
Every ArcDuels node also publishes each objective- and loadout-compatible arena,
its player-facing name, availability, queue depth, and SHA-256 fingerprints for
its current kit loadouts. Challenge setup offers
either automatic load-aware routing or an exact server and arena. An exact busy
arena remains pinned and queues the pair there; it never silently falls back to
another backend. A KIT challenge can route only to a node advertising the exact
loadout generation captured when the challenge was created, and the selected
host checks that fingerprint again before durable escrow or match startup. No
fixed arena server is configured or assumed.
After a network match, players are moved to the configured lobby on the arena
backend and offered a clickable return. The origin row remains unclaimed until
the player returns, the origin synchronizer settles, and the live inventory is
compared with the saved bytes.

Redis remains fail-soft and MySQL remains the durable source of truth. If Redis
is unavailable at startup, ArcDuels closes every partial network resource,
logs a bounded warning, and continues with same-server challenges only. On
RusCrafting nodes, `redis.import-arc-credentials: true` securely reuses the
local ARC Redis endpoint and credentials from `plugins/ARC/modules/redis.yml`
or the legacy `plugins/ARC/config.yml`; the secret is never logged.

Every network node needs a unique `server-id` containing only letters, digits,
dot, underscore, or hyphen.

Keep that id stable for Redis, MySQL, and proxy routing, and configure a
separate player-facing MiniMessage name for every node that can appear in duel
menus or transfer notices:

```yaml
server-id: spawn
server-display-names:
  spawn: '<#ffb347>Спавн</#ffb347>'
  survival: '<#55ff8a>Выживание</#55ff8a>'
  parkour: '<#32d6ff>Паркур</#32d6ff>'
```

An unknown remote id falls back to the technical id and emits one bounded
operator warning; it never prevents recovery or routing.

Declare how each node synchronizes player data instead of encoding server names
in plugin logic:

```yaml
player-state:
  mode: PRESERVE # PRESERVE (default) or DISPOSABLE
own-inventory:
  enabled: true
player-data-sync:
  provider: HUSKSYNC # AUTO, HUSKSYNC, or NONE
  settle-delay-ticks: 40
post-match:
  return-policy: PROMPT # or AUTOMATIC
```

`HUSKSYNC` fails startup when HuskSync is absent. `AUTO` detects it. `NONE`
means inventories are isolated on that backend; such a node can advertise kit
arenas but ArcDuels suppresses its cross-server own-inventory capacity.
`player-state.mode: DISPOSABLE` is an explicit policy for a backend whose state
is temporary. It requires `provider: NONE` and `own-inventory.enabled: false`,
and permits KIT matches only. ArcDuels captures no local inventory, health, XP,
or durable recovery row in this mode; it keeps transient participant/return
location metadata and clears temporary kit/combat state when the match ends.
Existing local recovery rows are ignored and left unchanged. A disposable arena
host can use escrow read from remote preserving origins, which remain owned and
restored by those origins. A disposable remote origin cannot provide the durable
escrow required for a match hosted elsewhere, so cross-server preparation fails
closed. Keep normal gameplay backends on the default `PRESERVE` mode.

`PROMPT` keeps players at the arena's configured lobby and offers a return to
their origin server. If the arena has no lobby, each participant is moved to
their assigned arena spawn; ArcDuels never falls back to an unrelated primary
world. An exact rematch accepted by both players reuses the original durable
snapshot and starts from that lobby without a round trip through the origin.
An unrelated challenge still completes the normal recovery flow first.

## Live reload

`/duels admin reload` validates a complete candidate and publishes a new
configuration generation without disabling the plugin. The admin GUI reload
button uses the same path; `/duels admin arena reload` remains a compatibility
alias. A rejected candidate changes neither the current generation nor the
locale, menu, arena, or kit services.

All operator-owned YAML sources are captured as one immutable byte snapshot
before parsing. Their hashes are checked against disk immediately before the
commit, so concurrent edits—including an A→B→A replacement—cannot mix values
from different reads. Explicitly malformed section/scalar/list shapes and
invalid strict MiniMessage locale values reject the whole candidate and keep
the last-known-good generation.

The following settings apply live: challenge timeout, countdown and teleport
stabilization for newly created sessions, rematch and transfer windows,
boundary warnings, player-data settle delay, post-match policy and automatic-return retry window,
series round intermission, shutdown drain
timeout, celebration duration/fireworks, win broadcasts, group-invitation
timeout, group finish delay and new-draft layout/kit-policy defaults, GUI query limits and arena-name prompt timeout,
locale files, server display names, and GUI item roles. Existing challenges,
group invitations, and active sessions keep the
deadlines and match policy captured when they started.

Arena and kit files are parsed immediately but their validated replacement is
deferred while an arena, queue entry, challenge, group lobby, invitation, or
match is active. The latest candidate applies automatically when those flows
become idle. This prevents a best-of series or an open lobby from resolving an
id against a different catalog generation. A successful catalog replacement
also republishes the local arena/kit advertisement immediately instead of
waiting for the next Redis heartbeat.

Connection- and identity-owned settings require a normal server restart:
`server-id`, MySQL connection/pool/retention settings, Redis endpoint,
credentials and player-directory settings, `player-data-sync.provider`, and
`player-state.mode`.
Reload validates their types, ranges, provider availability, and effective
imported ARC Redis endpoint without opening a new connection. The effective
Redis credentials participate only in a one-way comparison fingerprint, so an
external credential change is reported without exposing its value. Until the
restart, active status commands and the admin GUI continue to identify the
startup `server-id`; reload reports only restart-owned path groups and never
their values or secrets.

```yaml
multiplayer:
  invitation-timeout-seconds: 45 # 5..600; captured per lobby
  finish-delay-ticks: 60         # 0..200; captured per match
  defaults:
    layout: FREE_FOR_ALL         # FREE_FOR_ALL, TWO_TEAMS, THREE_TEAMS
    kit-policy: SHARED           # SHARED or PER_PLAYER
    kit: classic                 # validated and published with the kit catalog

post-match:
  automatic-return-timeout-seconds: 120 # 30..600; captured per network match

series:
  round-intermission-ticks: 30           # 0..200; captured per BO series

gui:
  arena-name-input-timeout-seconds: 60 # 5..300; captured per prompt
  leaderboard-limit: 100               # 1..100; next render
  history-limit: 100                   # 1..100; next render
```

## Localization

ArcDuels ships `lang/ru.yml` and `lang/en.yml`. With
`locale.use-client-locale: true`, Russian clients receive Russian and other
clients receive English; `locale.default` is used for the console and when
client detection is disabled. External locale files can override any bundled
key while newly introduced keys continue to fall back to the JAR defaults.

Successful return feedback is opt-in to keep routine duel cleanup quiet.
`controller.network-return` controls the framed chat notice before a transfer
to the origin server, and `session.restored` controls the inventory-restored
action bar. Both are blank by default; set either locale value to nonblank
MiniMessage text to enable it. Recovery failures and snapshot-safety warnings
remain mandatory and are not suppressed by these settings.

## Winner celebration

Winner particles, sounds, and titles are always shown. Real firework rockets
are optional and enabled by default:

```yaml
celebration:
  fireworks:
    enabled: true
    count: 4
```

`count` is bounded to `1..5`. ArcDuels tags its rockets and cancels their entity
damage, so the visual celebration cannot hurt the winner or nearby players.

## MySQL TLS

`mysql.ssl-mode` maps directly to current Connector/J security modes:

- `DISABLED` — private trusted network only;
- `REQUIRED` — encryption without server identity verification;
- `VERIFY_CA` — trusted certificate authority validation;
- `VERIFY_IDENTITY` — CA and hostname validation; recommended default.

Credentials are passed as Hikari properties, never embedded in the JDBC URL or
the redacted connection diagnostics.

ArcDuels retries only transactions that MySQL explicitly rolled back as a
deadlock victim or lock-wait timeout. Retries are bounded and use backoff;
connection loss and unknown commit outcomes are not retried at this layer.

## Arenas

`countdown-seconds` accepts `0..10`; `0` activates combat immediately after
both durable snapshots, kit application, and arena teleports have completed.
`teleport-stabilization-ticks` accepts `0..20` and defaults to `3`. During this
short window ArcDuels treats the assigned arena spawn as authoritative, clears
stale velocity, and reanchors a player only if another movement source displaced
them. Countdown activation is delayed by the same number of ticks, including
when `countdown-seconds` is zero.

Each enabled arena requires two isolated spawns in a loaded world. The bundled
example is disabled deliberately so a fresh install cannot teleport players to
unsafe placeholder coordinates.

```yaml
arenas:
  colosseum:
    enabled: true
    display-name: Colosseum
    allowed-loadouts: [OWN_INVENTORY, KIT]
    allowed-objectives: [ELIMINATION, KING_OF_THE_HILL, SUMO, BOXING, COMBO]
    first-spawn: { world: duels, x: -8.5, y: 65, z: 0.5, yaw: -90, pitch: 0 }
    second-spawn: { world: duels, x: 8.5, y: 65, z: 0.5, yaw: 90, pitch: 0 }
    lobby: { world: duels, x: 0.5, y: 65, z: 20.5, yaw: 180, pitch: 0 }
    post-match-action: LOCAL_LOBBY # or RETURN_TO_ORIGIN
    bounds:
      min: { x: -100, y: -64, z: -100 }
      max: { x: 100, y: 320, z: 100 }
    hill:
      center: { world: duels, x: 0.5, y: 65, z: 0.5, yaw: 0, pitch: 0 }
      radius: 3.5
      height: 3.0
```

Group starts are generated from the verified axis between `first-spawn` and
`second-spawn`, then constrained by `bounds`. Free-for-all distributes players
over equal sectors. Two- and three-team layouts put each team on an
opposite/equidistant side and keep teammates in compact centred rows, facing
the arena centre. The global `multiplayer.spawn-placement` section controls
radius scale, teammate spacing, minimum player separation, and horizontal
bounds inset; all four values are strict reloadable configuration.
Generated starts are also snapped to safe standing blocks in the walkable
component of `first-spawn`, so a broad safety bound cannot place a participant
behind a wall or barrier that separates them from the rest of the arena.

ArcDuels calculates the entire requested 3–12-player layout before it creates a
lobby or sends an invitation. If no enabled arena can safely fit that exact
size and team layout, the host gets an actionable refusal while the setup menu
stays open. A later reservation race is reported separately as “all suitable
arenas are occupied.” Group and 1v1 paths share the same exclusive arena lease,
so the two runtimes cannot overlap.

The group GUI can invite players from the authenticated network directory, not
only the current Paper node. Invite responses are sent through Redis, accepted
participants are transferred to the host node, and the match starts only after
the complete signed lobby contract is ready there. A publish or transfer
failure cancels fail-closed instead of advancing a participant locally. Without
Redis, the same GUI remains available for local players only. It covers
free-for-all/two-team/three-team format, automatic balanced teams,
shared/per-player kit policy, per-player kit confirmation, and readiness. Group
matches are unranked BO1 elimination; existing cross-server 1v1 routing remains
independent.

Network group deadlines are bounded to the configured ten-minute maximum plus
a five-second clock-skew allowance. Oversized remote OFFER/PREPARE messages are
rejected before replay claiming, snapshot creation, or transfer.

`allowed-loadouts` is an arena policy, not a server role. It accepts
`OWN_INVENTORY`, `KIT`, or both; omitting it keeps both modes enabled for
backward compatibility. This lets one network dedicate individual arenas to
personal items or kits without ArcDuels knowing server names or topology.

`post-match-action` overrides the node-wide `post-match.return-policy` for one
arena. `LOCAL_LOBBY` keeps recovered players at its lobby and offers the safe
return action for network fights. `RETURN_TO_ORIGIN` returns them on the next
tick after the finale. For a same-server fight, `LOCAL_LOBBY` applies the saved
state first and then moves the player to the configured lobby.

`display-name` is plain player-facing text; it falls back to the arena id. The
server name is rendered separately through `server-display-names`.

`allowed-objectives` independently restricts the combat modes assigned to an
arena. It accepts `ELIMINATION`, `KING_OF_THE_HILL`, `SUMO`, `BOXING`, and
`COMBO`; omitting it enables all objectives for backward compatibility. KOTH
still requires a valid bounded hill zone. The plugin therefore supports a
network's local arena policy without hard-coding server names.

Arena reservations are exclusive. If all arenas are occupied, accepted pairs
wait in FIFO order without touching either player's inventory. Queue ownership
prevents either participant from entering another duel. Both spawns must be
inside the bounds and use the same loaded world. A title appears within
`boundary-warning-distance` blocks while the player approaches an edge, and a
player-only red particle strip makes the nearest horizontal edge visible.
Crossing the safety envelope is clamped without awarding either player a win.
New arenas start with a 200x200 full-height safety envelope centered on the
administrator; physical walls remain the intended gameplay boundary. Safety
envelopes may overlap when the physical arena builds are separated. Only scoped
ArcDuels teleports and in-bounds combat teleports are accepted while a player
owns an arena.

Network arena heartbeats distinguish both objective support and allowed
loadouts. A challenge is never routed to a node without a compatible arena.
Stale or spoofed heartbeats are ignored; a capacity race is still safe because
the destination's normal exclusive FIFO allocator is the final authority.

Operators can configure arenas in game. Any point edit disables the arena until
the full definition validates again. Direct arena edits remain blocked while a
match owns an arena or a pair is waiting; full configuration reload instead
validates the new catalog and defers its publication until the runtime is idle.

```text
/duels admin arena create <id>
/duels admin arena setspawn <id> <1|2>
/duels admin arena setlobby <id>
/duels admin arena setcorner <id> <1|2>
/duels admin arena sethill <id> [radius] [height]
/duels admin arena setloadouts <id> <all|own|kit>
/duels admin arena setobjectives <id> <all|elimination|koth|sumo|boxing|combo...>
/duels admin arena enable|disable <id>
/duels admin arena list
/duels admin arena info <id>
/duels admin reload
/duels admin arena reload # compatibility alias
```

`/duels admin` opens the graphical editor. The commands remain available for
automation and console operation; the arena editor cycles the same loadout
policy and opens a dedicated objective allowlist directly in the arena details
screen.

## Kits

Bundled kits live in `loadouts.yml`, not the general runtime configuration.
arc-core merge-forward loading preserves operator-owned values and adds newly
bundled kits or fields on upgrade. An existing legacy `config.yml` `kits`
section remains an authoritative compatibility override and can be removed
after its values have been reconciled into `loadouts.yml`.

Kit inventory entries accept compact `MATERIAL [amount]` values or structured
items with `material`, `amount`, `enchantments`, and `unbreakable`. Slots are
`0..35`; `offhand` and armor have dedicated keys. Invalid materials,
enchantments, levels, oversized stacks, duplicate case-normalized ids, and
unknown kits stop startup instead of failing halfway through a match. Every kit
picker builds its visible contents from the parsed runtime `ItemStack`s,
including amounts and enchantment levels, so descriptive lore cannot drift from
what the match actually equips.

Both own-inventory and kit modes snapshot both players on their origin backend and restore their
original location, inventory, armor, off-hand, health, hunger, experience, game
mode, flight state, cursor item, selected slot, movement state, and potion
effects after completion, disconnect, cancellation, or shutdown. Items use
Paper's versioned NBT byte format so Minecraft data conversion can migrate them
after an upgrade. After exact state application, verification, and a synchronous
save of Paper's playerdata, one InnoDB transaction copies the exact active row
to `arcduels_player_state_archive` and deletes it from active recovery. A lost
transaction response is safe to retry. Archived rows are never auto-applied, so
retention cannot rewind or duplicate a player's later inventory. A crash before
that transaction commits leaves the active row and causes the same idempotent
restore on the next join.

Controlled `KIT` matches temporarily cap `MAX_HEALTH` at 20 and clear absorption
for the whole round, including health modifiers added by AuraSkills, EliteMobs,
or another plugin. The transient cap is removed before recovery. `OWN_INVENTORY`
matches deliberately retain the player's current maximum health and bonuses.

The active row is an unclaimed recovery and appears in the player's `/duel`
menu when no live match owns it. Applying and verifying the exact state, saving
playerdata, and moving the row to the archive claims it. Players cannot replay
claimed rows. `/duels admin recover <online-player>` first claims an active row,
or explicitly replays the newest retained row when no active recovery remains.
Retained replay must run on the snapshot's owning backend so its saved world and
location can be resolved safely.

With `player-data-sync.provider: HUSKSYNC`, ArcDuels waits for the successful
login-sync completion event before capture, arena preparation, comparison, or
recovery. A transfer or fresh login therefore cannot race duel inventory logic
against network player-data application. A `NONE` arena backend never claims
or applies an origin snapshot.

Join-time recovery waits for the same HuskSync completion signal and then an
additional configurable stabilization window before applying an unclaimed
snapshot. This prevents a late network inventory load from replacing the
restored state:

On return, ArcDuels compares storage, armor, off-hand, cursor, and selected slot
after the configured settle delay. If they already match, it performs no
inventory setter, restores only the remaining player state and origin location
when needed, and then claims the exact row. If they differ, it applies, verifies,
and saves the origin snapshot before claiming it.

The value is bounded to `0..1200` ticks. Recovery remains locked and unclaimed
until application, exact verification, playerdata save, and archival succeed.

Restored snapshots are retained for seven days by default and expired archive
rows are purged in bounded batches once per hour. Both values are configurable:

```yaml
mysql:
  inventory-snapshots:
    retention-days: 7
    cleanup-interval-minutes: 60
```

The retention period is bounded to `1..3650` days. Cleanup can run every
`1..10080` minutes and never touches active recovery rows. A snapshot belonging
to another network node locks duel state and identifies the originating
`server-id` instead of applying world data on the wrong server.

During a graceful Paper shutdown, ArcDuels applies every local online snapshot,
saves playerdata, and waits for already-started active-to-archive transactions
before the storage pool closes. The wait is deliberately bounded; a timeout or
database failure leaves the active snapshot unclaimed and retryable on the next
join instead of discarding recovery authority:

```yaml
shutdown:
  recovery-timeout-ms: 5000 # 100..30000
```

The bundled starter kits are `classic`, `axe`, `archer`, `uhc`, `tank`, `sumo`,
`boxing`, `crossbow`, `trident`, `mace`, `berserker`, `rod`, and `knockback`.
Sumo and hit-race objectives use their controlled kits only. The UHC selection
starts with natural regeneration disabled; every setting remains visible before
the challenge is sent.

`/duel` opens the main hub. The opponent picker includes players from every
ProxyARC backend and shows their current server. Challenge setup is deliberately hierarchical:
opponent → objective → loadout → rules → arena → confirmation. The arena step
supports automatic routing or one exact arena on one exact backend. Rules include
BO1/BO3/BO5, ranked kit matches, sudden-death time, projectiles, consumables,
ender pearls, natural regeneration, and KOTH capture time. The recipient sees
the selected rules before accepting. Boxing ends at a configurable total-hit
target; Combo ends at a configurable unanswered-hit streak, reset by the
opponent's next direct melee hit. Both disable health damage, projectiles,
consumables, pearls, regeneration, and sudden death. Own-inventory matches
remain unranked.

Player names in duel chat cards are interactive. Hovering shows rating, wins,
losses, win rate, and streak; clicking runs `/duel <player>` and opens that
player's challenge setup. Untrusted names are inserted as plain text, never as
MiniMessage markup or command syntax.

The main menu, opponent and objective choices, guide, statistics and results
use native dialogs. The main guide includes current arena and queue counts.
The shared footer follows actual visits, including the Activities menu. A direct
command has a Close footer. Kit contents, match drafts, group lobbies and the
arena editor use inventories. The legacy layout IDs remain valid on upgrade.
Native captions and guides use the `dialog` section in each locale bundle.

Open My stats → Match history or run `/duel history`. The history records the complete accepted
rules, exact server and arena, score, completion reason, ratings, and last-known
names. Selecting a result opens the head-to-head record. For
`rematch-window-seconds` (default `180`, bounded to `30..900`) either participant
can request the exact same rules and arena; the other participant confirms with
the same action. A removed arena never silently falls back to another one.

The final rules screen has an optional saved-setups entry. Each player owns five
MySQL-backed slots. An empty slot saves the current draft; existing slots can be
applied, overwritten, or deleted. A missing kit blocks application. A missing
exact arena requires an explicit right click to switch that setup to automatic
arena selection. The ordinary opponent → objective → loadout → rules → confirm
path receives no extra page or required click.

## GUI item roles

Bundled GUI items are ordinary vanilla materials. Deployments can override
`gui.items.<role>` with a matching `material` and `custom-model-data` pair. The
plugin applies model data with Paper's modern data-component API and never
hard-codes resource-pack numbers. Standard roles include `background`, `back`,
`previous`, `next`, `info`, `refresh`, and `confirm`.

`gui.leaderboard-limit` and `gui.history-limit` cap the records fetched for a
new menu render. `gui.arena-name-input-timeout-seconds` controls newly opened
administrator chat prompts; a prompt already open keeps its original deadline.

## Commands

- `/duel` — open the main hub;
- `/duel <player>` — open objective selection for that player;
- `/duel accept [challenge-id]`, `/duel deny [challenge-id]`;
- `/duel cancel`;
- `/duel leave` — forfeit the current match;
- `/duel return` — accept the pending post-match return to the origin backend;
- `/duel stats [network-online-player]`;
- `/duel top` — open the global leaderboard.
- `/duel history` — open personal match history and head-to-head records;
- `/duel rematch [match-id]` — request the latest or selected exact rematch;
- `/duels admin` — arena management menu in game, status and common actions in the local console;
- `/duels admin status` — active arenas and FIFO waiters;
- `/duels admin qa server|player [online-player]|arena <id>` — in-game admin bot checks
  (`ARCDUELS_QA`). Server checks return only the four counters from admin status.
  Player checks omit names and UUIDs. Technical diagnostics (`ARCDUELS_DEBUG`)
  require the local console, including the legacy `/duels admin debug` alias;
- `/duels debug [server]` — stable machine-readable runtime counts;
- `/duels debug player <online-player>` — match phase, arena boundary,
  recovery/return state, effective health and the kit-health cap;
- `/duels debug arena <id>` — loaded/reserved state, post-match action,
  compatible rules and exact bounds;
- `/duels admin recover <online-player>` — claim an exact pending recovery, or
  replay the newest claimed snapshot as an administrator.

Player commands require `arcduels.use`, granted by default. Administrative
commands require `arcduels.admin`, granted to operators by default.
`arcduels.bypass` lets trusted staff use otherwise blocked commands while their
duel state is locked; it is granted to operators by default.

During a match, chat/reply commands plus `/duel`, `/duel leave`, and `/duel stats`
remain available. Other commands are blocked to prevent external
teleport, inventory, and state plugins from breaking match isolation.

When WorldGuard is installed, enabled arenas are sampled at load time and a
warning names points covered by a PvP denial. ArcDuels cancels WorldGuard's
denial event only when both players belong to the same active duel and remain
inside that arena. Bucket interaction, placement, and pickup are likewise
overridden only for an active participant, inside the assigned arena, when
consumables are enabled; this includes WorldGuard's earlier interact denial.
Fluid propagation is bounded and every affected block is restored after the
round. Spawn protection and unrelated combat or building remain unchanged.

## Magic duels

`loadouts.yml` includes the `magic` kit (seven ARC staves and no armor). It stays
inside `KIT` selection, so both 1v1 and group duels use the normal arena and
return lifecycle. ARC must supply `ArcStaffSpellService`; without a compatible
provider only magical kits are omitted, with a startup warning. Ordinary kits
remain available. ARC owns the `arc-staff-spells-api:0.1.0` runtime classes;
ArcDuels compiles against that API without shading it.

Each magic kit declares `magic: true`, `magic-damage-multiplier: 0.4` and
`items.<slot>.staff-spell` (`chain`, `mark`, `lance`, `ember`, `icicle`, `fault`,
`necromancer`). Player damage uses the configured base spell damage and this
multiplier, without EliteMobs progression. ARC validates the active match,
round and opponent again at impact. Kit fingerprints include spell IDs,
provider gameplay tuning and the PvP multiplier to reject incompatible nodes.

ARC StaffSpells owns Q and F staff routing both in normal worlds and in magical
duels. Q uses the selected staff's unique ability; F uses its themed mobility.
ArcDuels contributes only the active-round admission, arena-boundary and
authorized-teleport policy. Shift + F remains ARC's menu shortcut. ArcDuels no
longer registers independent Echo/Q or Blink/F listeners, so those old actions
cannot race the shared staff route.

The `magic-duel.blink` and `magic-duel.echo` sections remain in the bundled
configuration for existing-file compatibility, but their values are deprecated
and ignored. They no longer configure Q/F staff behavior or block configuration
reload when malformed.

Focused checks: `KitRegistryMagicTest`, `ArcDuelsConfigDefaultsTest` and
`LocaleParityTest`. Tests can use the uncommitted provider API through
`-PstaffSpellApiJar=/absolute/path/arc-staff-spells-api-0.1.0.jar`.
