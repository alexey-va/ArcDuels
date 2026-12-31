package ru.ruscrafting.duels.paper

import com.google.gson.JsonParser
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.kyori.adventure.text.format.TextDecoration
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Bukkit
import org.bukkit.entity.Player
import org.bukkit.inventory.Inventory
import org.mockbukkit.mockbukkit.entity.PlayerMock
import ru.arc.paper.network.BackendTransferResult
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation
import ru.arc.redis.InMemoryRedis
import ru.arc.redis.RedisOperations
import ru.arc.redis.ServerIdentity
import ru.ruscrafting.duels.domain.KitId
import ru.ruscrafting.duels.domain.MultiplayerKitPolicy
import ru.ruscrafting.duels.domain.MultiplayerLayout
import ru.ruscrafting.duels.domain.PlayerId
import ru.ruscrafting.duels.domain.ServerId
import ru.ruscrafting.duels.redis.CrossServerGroupBus
import ru.ruscrafting.duels.redis.CrossServerGroupMessage
import ru.ruscrafting.duels.redis.GroupLobbyMessageType
import ru.ruscrafting.duels.redis.GroupLobbyResponse
import ru.ruscrafting.duels.redis.NetworkGroupParticipant
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CompletableFuture

class MultiplayerInvitationMockBukkitTest : StringSpec({
    "setup requires three participants and never opens a chest or offers a second page for two candidates" {
        MockBukkitTestRuntime.open().use { paper ->
            failOnUnsupportedMockBukkitOperation {
                multiplayerHarness(paper, listOf("GroupHost", "Alpha", "Bravo")).use { harness ->
                    val gui = harness.registerGui()
                    val host = harness.players.first().apply { setLocale(Locale.ENGLISH) }

                    gui.open(host)
                    (host.openInventory.topInventory as Inventory?) shouldBe null
                    harness.has(host, "invite") shouldBe false
                    harness.click(host, "layout", "three_teams", "players")
                    harness.has(host, "next") shouldBe false
                    harness.click(host, "player_0", "exit")
                    harness.has(host, "invite") shouldBe false
                    harness.body(host).contains("three teams") shouldBe true
                    harness.click(host, "players", "player_1", "exit")
                    harness.has(host, "invite") shouldBe true
                    harness.screen(host).buttons.forEach { button ->
                        button.label.iterable(net.kyori.adventure.text.ComponentIteratorType.DEPTH_FIRST)
                            .none { it.decoration(TextDecoration.ITALIC) == TextDecoration.State.TRUE } shouldBe true
                    }
                    (host.openInventory.topInventory as Inventory?) shouldBe null
                    gui.close()
                }
            }
        }
    }

    "the picker skips players without duel access and checks accepted players again before starting" {
        MockBukkitTestRuntime.open().use { paper ->
            failOnUnsupportedMockBukkitOperation {
                multiplayerHarness(paper, listOf("Host", "Alpha", "Bravo", "Charlie")).use { harness ->
                    val gui = harness.registerGui()
                    val (host, alpha, bravo, charlie) = harness.players
                    charlie.addAttachment(harness.plugin, "arcduels.use", false)

                    gui.open(host)
                    harness.click(host, "players")
                    harness.has(host, "player_2") shouldBe false
                    harness.click(host, "player_0", "player_1", "exit", "invite")
                    gui.open(alpha)
                    harness.click(alpha, "accept")
                    alpha.addAttachment(harness.plugin, "arcduels.use", false)
                    gui.open(bravo)
                    harness.click(bravo, "accept")

                    gui.activeFlowCount() shouldBe 0
                    harness.manager.activeCount() shouldBe 0
                    harness.players.forEach { harness.dialogs.current(it) shouldBe null }
                    gui.close()
                }
            }
        }
    }

    "a network invite fails before delivery or snapshot when duel access is missing or revoked" {
        MockBukkitTestRuntime.open().use { paper ->
            failOnUnsupportedMockBukkitOperation {
                multiplayerHarness(paper, listOf("RemoteInvitee")).use { harness ->
                    val sessions = mockk<DuelSessionManager>(relaxed = true)
                    RemoteFixture(harness, sessions).use { fixture ->
                        val player = harness.players.single()
                        val denied = player.addAttachment(harness.plugin, "arcduels.use", false)
                        fixture.deliver(fixture.offer(player))
                        fixture.responses(GroupLobbyResponse.FAILED) shouldHaveSize 1
                        fixture.gui.activeFlowCount() shouldBe 0
                        player.nextComponentMessage() shouldBe null

                        player.removeAttachment(denied)
                        val offer = fixture.offer(player)
                        fixture.deliver(offer)
                        fixture.gui.openInvitation(player, offer.lobbyId)
                        harness.click(player, "accept")
                        player.addAttachment(harness.plugin, "arcduels.use", false)
                        fixture.deliver(fixture.prepare(offer))

                        verify(exactly = 0) { sessions.storeOriginSnapshot(any(), any(), true) }
                        fixture.responses(GroupLobbyResponse.FAILED) shouldHaveSize 2
                        fixture.gui.activeFlowCount() shouldBe 0
                        harness.dialogs.current(player) shouldBe null
                    }
                }
            }
        }
    }

    "setup rejects a thirteenth participant without losing the draft" {
        MockBukkitTestRuntime.open().use { paper ->
            failOnUnsupportedMockBukkitOperation {
                val names = listOf("GroupHost") + List(12) { "Candidate${it.toString().padStart(2, '0')}" }
                multiplayerHarness(paper, names).use { harness ->
                    val gui = harness.registerGui()
                    val host = harness.players.first().apply { setLocale(Locale.ENGLISH) }

                    gui.open(host)
                    harness.click(host, "players")
                    repeat(8) { harness.click(host, "player_$it") }
                    harness.click(host, "next", "player_0", "player_1", "player_2")
                    harness.dialogs.label("player_3") shouldBe "Candidate11"
                    harness.click(host, "player_3")
                    harness.body(host).contains("already has 12 players") shouldBe true
                    harness.dialogs.label("player_3") shouldBe "Candidate11"
                    harness.dialogs.label("player_2") shouldBe "✔ Candidate10"
                    harness.click(host, "exit")
                    harness.has(host, "invite") shouldBe true
                    harness.body(host).contains("12 / 12") shouldBe true
                    harness.players.drop(1).all { it.nextComponentMessage() == null } shouldBe true
                    gui.close()
                }
            }
        }
    }

    "setup refuses an impossible group match before sending invitations" {
        MockBukkitTestRuntime.open().use { paper ->
            failOnUnsupportedMockBukkitOperation {
                multiplayerHarness(
                    paper,
                    listOf("GroupHost", "Alpha", "Bravo"),
                    configureArena = { plugin ->
                        plugin.config.set("arenas.example.first-spawn.z", -1.0)
                        plugin.config.set("arenas.example.second-spawn.z", 1.0)
                    },
                ).use { harness ->
                    val gui = harness.registerGui()
                    val host = harness.players[0].apply { setLocale(Locale.ENGLISH) }

                    gui.open(host)
                    harness.invitePair(host)

                    harness.body(host).contains("no suitable group arena", ignoreCase = true) shouldBe true
                    harness.players.drop(1).all { it.nextComponentMessage() == null } shouldBe true
                    harness.has(host, "players") shouldBe true
                    harness.manager.activeCount() shouldBe 0
                    gui.close()
                }
            }
        }
    }

    "local invitation opens only for the invited member and exact lobby id" {
        MockBukkitTestRuntime.open().use { paper ->
            failOnUnsupportedMockBukkitOperation {
                multiplayerHarness(paper, listOf("GroupHost", "Alpha", "Bravo")).use { harness ->
                    val gui = harness.registerGui()
                    val host = harness.players[0].apply { setLocale(Locale.ENGLISH) }
                    val alpha = harness.players[1].apply { setLocale(Locale.ENGLISH) }

                    gui.open(host)
                    harness.invitePair(host)
                    val lobbyId = alpha.nextInvitationLobbyId()

                    val wrongId = UUID.randomUUID()
                    gui.openInvitation(alpha, wrongId)
                    harness.dialogs.current(alpha) shouldBe null
                    alpha.nextPlainMessage().contains("no longer available") shouldBe true

                    gui.openInvitation(host, lobbyId)
                    harness.has(host, "cancel") shouldBe true
                    host.nextPlainMessage().contains("no longer available") shouldBe true

                    gui.openInvitation(alpha, lobbyId)
                    harness.has(alpha, "accept") shouldBe true
                    assertArtwork(harness.screen(alpha))
                    gui.close()
                }
            }
        }
    }

    "local invitation cannot be accepted after its wall-clock deadline when ticks stall" {
        MockBukkitTestRuntime.open().use { paper ->
            failOnUnsupportedMockBukkitOperation {
                var settings = defaultRuntimeSettingsForInvitation().copy(multiplayerInvitationTimeout = Duration.ofSeconds(5))
                val clock = MutableInvitationClock(Instant.parse("2026-08-31T12:00:00Z"))
                multiplayerHarness(
                    paper,
                    listOf("DeadlineHost", "DeadlineAlpha", "DeadlineBravo"),
                    runtimeSettings = { settings },
                ).use { harness ->
                    val gui = harness.registerGui(clock = clock)
                    val host = harness.players[0].apply { setLocale(Locale.ENGLISH) }
                    val alpha = harness.players[1].apply { setLocale(Locale.ENGLISH) }

                    gui.open(host)
                    harness.invitePair(host)
                    val lobbyId = alpha.nextInvitationLobbyId()
                    gui.openInvitation(alpha, lobbyId)
                    harness.has(alpha, "accept") shouldBe true

                    clock.advance(Duration.ofSeconds(6))
                    harness.click(alpha, "accept")

                    harness.manager.activeCount() shouldBe 0
                    gui.activeFlowCount() shouldBe 0
                    alpha.nextPlainMessage().contains("expired") shouldBe true
                    gui.close()
                }
            }
        }
    }

    "local chat decline cancels the lobby releases everyone and preserves unrelated inventories" {
        MockBukkitTestRuntime.open().use { paper ->
            failOnUnsupportedMockBukkitOperation {
                multiplayerHarness(paper, listOf("GroupHost", "Alpha", "Bravo")).use { harness ->
                    val gui = harness.registerGui()
                    val host = harness.players[0].apply { setLocale(Locale.ENGLISH) }
                    val alpha = harness.players[1].apply { setLocale(Locale.ENGLISH) }
                    val bravo = harness.players[2].apply { setLocale(Locale.ENGLISH) }

                    gui.open(host)
                    harness.invitePair(host)
                    val lobbyId = alpha.nextInvitationLobbyId()
                    requireNotNull(bravo.nextComponentMessage())
                    gui.openInvitation(alpha, lobbyId)
                    val unrelated = Bukkit.createInventory(null, 9)
                    bravo.openInventory(unrelated)

                    gui.declineInvitation(alpha, lobbyId)

                    harness.dialogs.current(host) shouldBe null
                    harness.dialogs.current(alpha) shouldBe null
                    bravo.openInventory.topInventory shouldBe unrelated
                    host.nextPlainMessage().contains("declined") shouldBe true

                    gui.open(host)
                    gui.open(alpha)
                    harness.has(host, "players") shouldBe true
                    harness.has(alpha, "players") shouldBe true
                    gui.close()
                }
            }
        }
    }

    "member quit cancels an inviting lobby while an unrelated player stays untouched" {
        MockBukkitTestRuntime.open().use { paper ->
            failOnUnsupportedMockBukkitOperation {
                multiplayerHarness(paper, listOf("GroupHost", "Alpha", "Bravo", "Observer")).use { harness ->
                    val gui = harness.registerGui()
                    val host = harness.players[0].apply { setLocale(Locale.ENGLISH) }
                    val alpha = harness.players[1]
                    val observer = harness.players[3]
                    val unrelated = Bukkit.createInventory(null, 9)

                    gui.open(host)
                    harness.invitePair(host)
                    observer.openInventory(unrelated)
                    alpha.disconnect() shouldBe true

                    harness.dialogs.current(host) shouldBe null
                    observer.openInventory.topInventory shouldBe unrelated
                    host.nextPlainMessage().contains("left or became busy") shouldBe true
                    gui.open(host)
                    harness.has(host, "players") shouldBe true
                    gui.close()
                }
            }
        }
    }

    "busy local targets are omitted before the host can invite them" {
        MockBukkitTestRuntime.open().use { paper ->
            failOnUnsupportedMockBukkitOperation {
                multiplayerHarness(paper, listOf("GroupHost", "Busy", "Free")).use { harness ->
                    val duelSessions = mockk<DuelSessionManager>(relaxed = true)
                    val busyId = harness.players[1].uniqueId
                    every { duelSessions.isEngaged(any()) } answers { (args[0] as Player).uniqueId == busyId }
                    every { duelSessions.isStateLocked(any()) } returns false
                    val gui = harness.registerGui(duelSessions = duelSessions)
                    val host = harness.players.first()

                    gui.open(host)

                    harness.click(host, "players")
                    harness.screen(host).buttons.filter { it.id.value.startsWith("player_") }
                        .map { it.label.caption() } shouldContainExactly listOf("Free")
                    gui.close()
                }
            }
        }
    }

    "remote personal kit acceptance publishes the final kit once and becomes immutable" {
        MockBukkitTestRuntime.open().use { paper ->
            failOnUnsupportedMockBukkitOperation {
                multiplayerHarness(paper, listOf("RemoteInvitee")).use { harness ->
                    RemoteFixture(harness).use { fixture ->
                        val player = harness.players.single().apply { setLocale(Locale.ENGLISH) }
                        val offer = fixture.offer(player, kitPolicy = MultiplayerKitPolicy.PER_PLAYER, sharedKitId = null)
                        fixture.deliver(offer)
                        requireNotNull(player.nextComponentMessage())

                        fixture.gui.openInvitation(player, offer.lobbyId)
                        harness.body(player).contains("Archer") shouldBe true
                        harness.click(player, "kits", "kit_2")
                        harness.body(player).contains("Berserker") shouldBe true
                        val staleKit = harness.dialogs.key(player, "kits")
                        val staleAccept = harness.dialogs.key(player, "accept")
                        harness.click(player, "accept")
                        harness.dialogs.dispatch(player, staleKit)
                        harness.dialogs.dispatch(player, staleAccept)

                        harness.has(player, "accept") shouldBe false
                        harness.has(player, "kits") shouldBe false
                        harness.has(player, "leave") shouldBe true
                        harness.body(player).contains("Berserker") shouldBe true
                        assertArtwork(harness.screen(player))
                        fixture.responses(GroupLobbyResponse.ACCEPTED).map { it.kitId } shouldContainExactly listOf(KitId("berserker"))
                    }
                }
            }
        }
    }

    "network preparation must carry the personal kit the invitee accepted" {
        MockBukkitTestRuntime.open().use { paper ->
            failOnUnsupportedMockBukkitOperation {
                multiplayerHarness(paper, listOf("RemoteInvitee")).use { harness ->
                    val sessions = mockk<DuelSessionManager>(relaxed = true)
                    every { sessions.storeOriginSnapshot(any(), any(), true) } returns CompletableFuture.completedFuture(mockk())
                    RemoteFixture(harness, duelSessions = sessions).use { fixture ->
                        val player = harness.players.single()
                        val offer = fixture.offer(player, kitPolicy = MultiplayerKitPolicy.PER_PLAYER, sharedKitId = null)
                        fixture.deliver(offer)
                        fixture.gui.openInvitation(player, offer.lobbyId)
                        harness.click(player, "kits", "kit_2", "accept")
                        val changed = fixture.prepare(offer).copy(
                            participantKits = mapOf(PlayerId(player.uniqueId) to KitId("archer")),
                        )
                        fixture.deliver(changed)
                        fixture.responses(GroupLobbyResponse.FAILED) shouldHaveSize 1
                        verify(exactly = 0) { sessions.storeOriginSnapshot(any(), any(), true) }
                        fixture.observed.none { it.type == GroupLobbyMessageType.READY } shouldBe true
                    }
                }
            }
        }
    }

    "remote acceptance stays retryable when the response cannot be published" {
        MockBukkitTestRuntime.open().use { paper ->
            failOnUnsupportedMockBukkitOperation {
                multiplayerHarness(paper, listOf("RemoteInvitee")).use { harness ->
                    RemoteFixture(harness).use { fixture ->
                        val player = harness.players.single().apply { setLocale(Locale.ENGLISH) }
                        val offer = fixture.offer(player)
                        fixture.deliver(offer)
                        requireNotNull(player.nextComponentMessage())
                        fixture.gui.openInvitation(player, offer.lobbyId)
                        fixture.failLocalPublishes()

                        harness.click(player, "accept")

                        harness.has(player, "accept") shouldBe true
                        fixture.responses(GroupLobbyResponse.ACCEPTED) shouldHaveSize 0
                        fixture.gui.activeFlowCount() shouldBe 1
                        harness.body(player).contains("unavailable") shouldBe true
                        harness.click(player, "decline")
                        harness.has(player, "accept") shouldBe true
                        fixture.resumeLocalPublishes()
                        harness.click(player, "accept")
                        fixture.responses(GroupLobbyResponse.ACCEPTED) shouldHaveSize 1
                    }
                }
            }
        }
    }

    "unknown shared kit offer fails closed before invitation state is retained" {
        MockBukkitTestRuntime.open().use { paper ->
            failOnUnsupportedMockBukkitOperation {
                multiplayerHarness(paper, listOf("RemoteInvitee")).use { harness ->
                    RemoteFixture(harness).use { fixture ->
                        val player = harness.players.single().apply { setLocale(Locale.ENGLISH) }
                        val offer = fixture.offer(player, sharedKitId = KitId("not-a-real-kit"))

                        fixture.deliver(offer)

                        fixture.responses(GroupLobbyResponse.FAILED).map { it.lobbyId } shouldContainExactly
                            listOf(offer.lobbyId)
                        player.nextPlainMessage().contains("no longer available") shouldBe true
                        fixture.gui.activeFlowCount() shouldBe 0

                        fixture.gui.openInvitation(player, offer.lobbyId)

                        harness.dialogs.current(player) shouldBe null
                        player.nextPlainMessage().contains("no longer available") shouldBe true
                        fixture.gui.activeFlowCount() shouldBe 0
                    }
                }
            }
        }
    }

    "over-limit remote offer is rejected before chat or invitation state" {
        MockBukkitTestRuntime.open().use { paper ->
            failOnUnsupportedMockBukkitOperation {
                multiplayerHarness(paper, listOf("RemoteInvitee")).use { harness ->
                    val now = Instant.parse("2026-08-31T00:00:00Z")
                    val clock = MutableInvitationClock(now)
                    RemoteFixture(harness, clock = clock).use { fixture ->
                        val player = harness.players.single()
                        val acceptedWindow =
                            CrossServerGroupMessage.MAX_FUTURE_TTL_MILLIS +
                                CrossServerGroupMessage.CLOCK_SKEW_ALLOWANCE_MILLIS
                        val offer = fixture.offer(player, expiresAt = now.toEpochMilli() + acceptedWindow + 1L)

                        fixture.deliverWithWireExpiry(offer, offer.expiresAtEpochMillis)

                        player.nextComponentMessage() shouldBe null
                        fixture.gui.activeFlowCount() shouldBe 0
                    }
                }
            }
        }
    }

    "over-limit preparation cannot snapshot or transfer and does not poison a valid retry" {
        MockBukkitTestRuntime.open().use { paper ->
            failOnUnsupportedMockBukkitOperation {
                multiplayerHarness(paper, listOf("RemoteInvitee")).use { harness ->
                    val duelSessions = mockk<DuelSessionManager>(relaxed = true)
                    every { duelSessions.storeOriginSnapshot(any(), any(), true) } returns
                        CompletableFuture.completedFuture(mockk())
                    val transfers = mutableListOf<Pair<UUID, ServerId>>()
                    val now = Instant.parse("2026-08-31T00:00:00Z")
                    val clock = MutableInvitationClock(now)
                    RemoteFixture(
                        harness,
                        duelSessions = duelSessions,
                        transfer = PlayerTransfer { player, server ->
                            transfers += player.uniqueId to server
                            BackendTransferResult.SENT
                        },
                        clock = clock,
                    ).use { fixture ->
                        val player = harness.players.single()
                        val offer = fixture.offer(player, expiresAt = now.plusSeconds(30).toEpochMilli())
                        fixture.deliver(offer)
                        requireNotNull(player.nextComponentMessage())
                        fixture.gui.openInvitation(player, offer.lobbyId)
                        harness.click(player, "accept")
                        val acceptedWindow =
                            CrossServerGroupMessage.MAX_FUTURE_TTL_MILLIS +
                                CrossServerGroupMessage.CLOCK_SKEW_ALLOWANCE_MILLIS
                        val prepare = fixture.prepare(offer)
                        val overLimit =
                            prepare.copy(
                                messageId = "${prepare.messageId}:over-limit",
                                expiresAtEpochMillis = now.toEpochMilli() + acceptedWindow + 1L,
                            )

                        fixture.deliverWithWireExpiry(overLimit, overLimit.expiresAtEpochMillis)

                        verify(exactly = 0) { duelSessions.storeOriginSnapshot(any(), player, true) }
                        transfers shouldBe emptyList()
                        fixture.deliver(prepare)

                        verify(exactly = 1) { duelSessions.storeOriginSnapshot(any(), player, true) }
                        transfers shouldContainExactly listOf(player.uniqueId to fixture.hostServer)
                    }
                }
            }
        }
    }

    "remote chat decline is idempotent and removes the invitation without opening a GUI" {
        MockBukkitTestRuntime.open().use { paper ->
            failOnUnsupportedMockBukkitOperation {
                multiplayerHarness(paper, listOf("RemoteInvitee")).use { harness ->
                    RemoteFixture(harness).use { fixture ->
                        val player = harness.players.single().apply { setLocale(Locale.ENGLISH) }
                        val offer = fixture.offer(player)
                        fixture.deliver(offer)
                        requireNotNull(player.nextComponentMessage())

                        fixture.gui.declineInvitation(player, offer.lobbyId)
                        fixture.gui.declineInvitation(player, offer.lobbyId)

                        harness.dialogs.current(player) shouldBe null
                        fixture.responses(GroupLobbyResponse.DECLINED) shouldHaveSize 1
                        player.nextPlainMessage().contains("declined") shouldBe true
                        player.nextPlainMessage().contains("no longer available") shouldBe true
                    }
                }
            }
        }
    }

    "remote invitation timeout publishes failure closes only its own GUI and permits a fresh offer" {
        MockBukkitTestRuntime.open().use { paper ->
            failOnUnsupportedMockBukkitOperation {
                multiplayerHarness(paper, listOf("RemoteInvitee")).use { harness ->
                    val now = Instant.parse("2026-08-31T00:00:00Z")
                    val clock = MutableInvitationClock(now)
                    RemoteFixture(harness, clock = clock).use { fixture ->
                        val player = harness.players.single().apply { setLocale(Locale.ENGLISH) }
                        val first = fixture.offer(player, expiresAt = now.plusMillis(100).toEpochMilli())
                        fixture.deliver(first)
                        requireNotNull(player.nextComponentMessage())
                        fixture.gui.openInvitation(player, first.lobbyId)

                        paper.performTicks(2)

                        harness.has(player, "accept") shouldBe true
                        fixture.responses(GroupLobbyResponse.FAILED) shouldHaveSize 0
                        clock.advance(Duration.ofMillis(101))
                        paper.performTicks(2)

                        harness.dialogs.current(player) shouldBe null
                        fixture.responses(GroupLobbyResponse.FAILED).map { it.lobbyId } shouldContainExactly listOf(first.lobbyId)
                        player.nextPlainMessage().contains("expired") shouldBe true

                        val second = fixture.offer(player, expiresAt = now.plusSeconds(30).toEpochMilli())
                        fixture.deliver(second)
                        player.nextInvitationLobbyId() shouldBe second.lobbyId
                    }
                }
            }
        }
    }

    "expired and busy remote offers fail closed without distracting the player" {
        MockBukkitTestRuntime.open().use { paper ->
            failOnUnsupportedMockBukkitOperation {
                multiplayerHarness(paper, listOf("RemoteInvitee")).use { harness ->
                    val player = harness.players.single()
                    val duelSessions = mockk<DuelSessionManager>(relaxed = true)
                    val now = Instant.parse("2026-08-31T00:00:00Z")
                    RemoteFixture(harness, duelSessions = duelSessions, clock = Clock.fixed(now, ZoneOffset.UTC)).use { fixture ->
                        val expired = fixture.offer(player, expiresAt = now.minusMillis(1).toEpochMilli())
                        fixture.deliver(expired)
                        player.nextComponentMessage() shouldBe null

                        every { duelSessions.isEngaged(player) } returns true
                        val busy = fixture.offer(player, expiresAt = now.plusSeconds(30).toEpochMilli())
                        fixture.deliver(busy)
                        player.nextComponentMessage() shouldBe null

                        fixture.responses(GroupLobbyResponse.FAILED).map { it.lobbyId } shouldContainExactly
                            listOf(expired.lobbyId, busy.lobbyId)
                    }
                }
            }
        }
    }

    "snapshot failure publishes one failed response and never transfers the player" {
        MockBukkitTestRuntime.open().use { paper ->
            failOnUnsupportedMockBukkitOperation {
                multiplayerHarness(paper, listOf("RemoteInvitee")).use { harness ->
                    val duelSessions = mockk<DuelSessionManager>(relaxed = true)
                    every { duelSessions.storeOriginSnapshot(any(), any(), true) } returns
                        CompletableFuture.failedFuture(IllegalStateException("snapshot unavailable"))
                    val transfers = mutableListOf<Pair<UUID, ServerId>>()
                    RemoteFixture(
                        harness,
                        duelSessions = duelSessions,
                        transfer = PlayerTransfer { player, server ->
                            transfers += player.uniqueId to server
                            BackendTransferResult.SENT
                        },
                    ).use { fixture ->
                        val player = harness.players.single()
                        val offer = fixture.offer(player)
                        fixture.deliver(offer)
                        requireNotNull(player.nextComponentMessage())
                        fixture.gui.openInvitation(player, offer.lobbyId)
                        harness.click(player, "accept")

                        fixture.deliver(fixture.prepare(offer))
                        paper.performTicks(2)

                        verify(exactly = 1) { duelSessions.storeOriginSnapshot(any(), player, true) }
                        fixture.responses(GroupLobbyResponse.FAILED) shouldHaveSize 1
                        transfers shouldBe emptyList()
                    }
                }
            }
        }
    }

    "duplicate preparation snapshots once then publishes one ready and transfers once" {
        MockBukkitTestRuntime.open().use { paper ->
            failOnUnsupportedMockBukkitOperation {
                multiplayerHarness(paper, listOf("RemoteInvitee")).use { harness ->
                    val duelSessions = mockk<DuelSessionManager>(relaxed = true)
                    val snapshot = CompletableFuture<StoredPlayerSnapshot>()
                    every { duelSessions.storeOriginSnapshot(any(), any(), true) } returns snapshot
                    val transfers = mutableListOf<Pair<UUID, ServerId>>()
                    RemoteFixture(
                        harness,
                        duelSessions = duelSessions,
                        transfer = PlayerTransfer { player, server ->
                            transfers += player.uniqueId to server
                            BackendTransferResult.SENT
                        },
                    ).use { fixture ->
                        val player = harness.players.single()
                        val offer = fixture.offer(player)
                        fixture.deliver(offer)
                        requireNotNull(player.nextComponentMessage())
                        fixture.gui.openInvitation(player, offer.lobbyId)
                        harness.click(player, "accept")

                        val prepare = fixture.prepare(offer)
                        fixture.deliver(prepare)
                        fixture.deliver(prepare.copy(messageId = "${prepare.messageId}:retry"))
                        verify(exactly = 1) { duelSessions.storeOriginSnapshot(any(), player, true) }

                        snapshot.complete(mockk())
                        paper.performTicks(2)
                        fixture.deliver(prepare.copy(messageId = "${prepare.messageId}:after-ready"))
                        verify(exactly = 1) { duelSessions.storeOriginSnapshot(any(), player, true) }

                        fixture.observed.filter { it.type == GroupLobbyMessageType.READY && it.sourceServer == fixture.localServer } shouldHaveSize 1
                        transfers shouldContainExactly listOf(player.uniqueId to fixture.hostServer)
                    }
                }
            }
        }
    }

    listOf(
        BackendTransferResult.PLAYER_OFFLINE,
        BackendTransferResult.TRANSFER_CLOSED,
        BackendTransferResult.SEND_FAILED,
    ).forEach { transferResult ->
        "group preparation fails closed when backend transfer returns $transferResult" {
            MockBukkitTestRuntime.open().use { paper ->
                failOnUnsupportedMockBukkitOperation {
                    multiplayerHarness(paper, listOf("RemoteInvitee")).use { harness ->
                        val duelSessions = mockk<DuelSessionManager>(relaxed = true)
                        every { duelSessions.storeOriginSnapshot(any(), any(), true) } returns
                            CompletableFuture.completedFuture(mockk())
                        every { duelSessions.requestRecovery(any()) } returns true
                        var transferCalls = 0
                        RemoteFixture(
                            harness,
                            duelSessions = duelSessions,
                            transfer = PlayerTransfer { _, _ ->
                                transferCalls += 1
                                transferResult
                            },
                        ).use { fixture ->
                            val player = harness.players.single().apply { setLocale(Locale.ENGLISH) }
                            val offer = fixture.offer(player)
                            fixture.deliver(offer)
                            requireNotNull(player.nextComponentMessage())
                            fixture.gui.openInvitation(player, offer.lobbyId)
                            harness.click(player, "accept")

                            val prepare = fixture.prepare(offer)
                            fixture.deliver(prepare)
                            paper.performTicks(2)

                            transferCalls shouldBe 1
                            fixture.observed.filter {
                                it.type == GroupLobbyMessageType.READY && it.sourceServer == fixture.localServer
                            } shouldHaveSize 1
                            fixture.responses(GroupLobbyResponse.FAILED) shouldHaveSize 1
                            fixture.gui.activeFlowCount() shouldBe 0
                            verify(exactly = 1) { duelSessions.requestRecovery(player) }
                            player.nextPlainMessage().contains("Everyone is ready") shouldBe true
                            player.nextPlainMessage().contains("unavailable") shouldBe true

                            fixture.deliver(prepare.copy(messageId = "${prepare.messageId}:retry"))

                            transferCalls shouldBe 1
                            verify(exactly = 1) { duelSessions.storeOriginSnapshot(any(), player, true) }
                            verify(exactly = 1) { duelSessions.requestRecovery(player) }
                        }
                    }
                }
            }
        }
    }

    "network cancellation during preparation recovers the participant and preserves a new inventory" {
        MockBukkitTestRuntime.open().use { paper ->
            failOnUnsupportedMockBukkitOperation {
                multiplayerHarness(paper, listOf("RemoteInvitee")).use { harness ->
                    val duelSessions = mockk<DuelSessionManager>(relaxed = true)
                    val snapshot = CompletableFuture<StoredPlayerSnapshot>()
                    every { duelSessions.storeOriginSnapshot(any(), any(), true) } returns snapshot
                    every { duelSessions.requestRecovery(any()) } returnsMany listOf(false, true)
                    val transfers = mutableListOf<Pair<UUID, ServerId>>()
                    RemoteFixture(
                        harness,
                        duelSessions = duelSessions,
                        transfer = PlayerTransfer { player, server ->
                            transfers += player.uniqueId to server
                            BackendTransferResult.SENT
                        },
                    ).use { fixture ->
                        val player = harness.players.single()
                        val offer = fixture.offer(player)
                        fixture.deliver(offer)
                        requireNotNull(player.nextComponentMessage())
                        fixture.gui.openInvitation(player, offer.lobbyId)
                        harness.click(player, "accept")
                        fixture.deliver(fixture.prepare(offer))
                        paper.performTicks(2)

                        val unrelated = Bukkit.createInventory(null, 9)
                        player.openInventory(unrelated)
                        fixture.deliver(fixture.cancel(offer))

                        player.openInventory.topInventory shouldBe unrelated
                        verify(exactly = 1) { duelSessions.requestRecovery(player) }
                        verify(exactly = 1) { duelSessions.handleJoin(player) }

                        snapshot.complete(mockk())
                        paper.performTicks(2)

                        fixture.observed.none {
                            it.type == GroupLobbyMessageType.READY && it.sourceServer == fixture.localServer
                        } shouldBe true
                        transfers shouldBe emptyList()
                        fixture.gui.activeFlowCount() shouldBe 0
                        verify(exactly = 2) { duelSessions.requestRecovery(player) }
                        verify(exactly = 1) { duelSessions.handleJoin(player) }
                    }
                }
            }
        }
    }

    "snapshot completion after the wall deadline recovers without ready or transfer" {
        MockBukkitTestRuntime.open().use { paper ->
            failOnUnsupportedMockBukkitOperation {
                multiplayerHarness(paper, listOf("RemoteInvitee")).use { harness ->
                    val duelSessions = mockk<DuelSessionManager>(relaxed = true)
                    val snapshot = CompletableFuture<StoredPlayerSnapshot>()
                    every { duelSessions.storeOriginSnapshot(any(), any(), true) } returns snapshot
                    every { duelSessions.requestRecovery(any()) } returns true
                    val transfers = mutableListOf<Pair<UUID, ServerId>>()
                    val now = Instant.parse("2026-08-31T00:00:00Z")
                    val clock = MutableInvitationClock(now)
                    RemoteFixture(
                        harness,
                        duelSessions = duelSessions,
                        transfer = PlayerTransfer { player, server ->
                            transfers += player.uniqueId to server
                            BackendTransferResult.SENT
                        },
                        clock = clock,
                    ).use { fixture ->
                        val player = harness.players.single()
                        val offer = fixture.offer(player, expiresAt = now.plusSeconds(30).toEpochMilli())
                        fixture.deliver(offer)
                        requireNotNull(player.nextComponentMessage())
                        fixture.gui.openInvitation(player, offer.lobbyId)
                        harness.click(player, "accept")
                        fixture.deliver(fixture.prepare(offer))
                        verify(exactly = 1) { duelSessions.storeOriginSnapshot(any(), player, true) }

                        clock.advance(Duration.ofSeconds(31))
                        snapshot.complete(mockk())
                        paper.performTicks(2)

                        fixture.responses(GroupLobbyResponse.FAILED).map { it.lobbyId } shouldContainExactly
                            listOf(offer.lobbyId)
                        fixture.observed.none {
                            it.type == GroupLobbyMessageType.READY && it.sourceServer == fixture.localServer
                        } shouldBe true
                        transfers shouldBe emptyList()
                        fixture.gui.activeFlowCount() shouldBe 0
                        verify(exactly = 1) { duelSessions.requestRecovery(player) }
                        verify(exactly = 0) { duelSessions.handleJoin(player) }
                    }
                }
            }
        }
    }
})

private fun defaultRuntimeSettingsForInvitation(): ArcDuelsRuntimeSettings =
    ArcDuelsRuntimeSettings.parse(org.bukkit.configuration.MemoryConfiguration()).settings

private class MutableInvitationClock(
    private var current: Instant,
    private val zone: ZoneId = ZoneOffset.UTC,
) : Clock() {
    override fun getZone(): ZoneId = zone

    override fun withZone(zone: ZoneId): Clock = MutableInvitationClock(current, zone)

    override fun instant(): Instant = current

    fun advance(duration: Duration) {
        current = current.plus(duration)
    }
}

private class RemoteFixture(
    private val harness: MultiplayerHarness,
    duelSessions: DuelSessionManager = mockk(relaxed = true),
    transfer: PlayerTransfer = PlayerTransfer { _, _ -> BackendTransferResult.SENT },
    private val clock: Clock = Clock.systemUTC(),
) : AutoCloseable {
    val hostServer = ServerId("parkour")
    val localServer = ServerId("group-test")
    private val hostRedis = InMemoryRedis(ServerIdentity { hostServer.value })
    private val localStorage = InMemoryRedis(ServerIdentity { localServer.value })
    private val localRedis = ControllablePublishRedis(localStorage)
    private val hostBus = CrossServerGroupBus(hostRedis, hostServer, clock = clock)
    private val localBus = CrossServerGroupBus(localRedis, localServer, clock = clock)
    val observed = mutableListOf<CrossServerGroupMessage>()
    private val observation = localBus.subscribe(observed::add)
    val gui = harness.registerGui(groupBus = localBus, transfer = transfer, duelSessions = duelSessions, clock = clock)

    fun failLocalPublishes() {
        localRedis.failPublish = true
    }

    fun resumeLocalPublishes() {
        localRedis.failPublish = false
    }

    fun offer(
        player: Player,
        kitPolicy: MultiplayerKitPolicy = MultiplayerKitPolicy.SHARED,
        sharedKitId: KitId? = KitId("classic"),
        expiresAt: Long = System.currentTimeMillis() + 30_000L,
    ): CrossServerGroupMessage {
        val host = NetworkGroupParticipant(PlayerId(UUID.randomUUID()), "RemoteHost", hostServer)
        val teammate = NetworkGroupParticipant(PlayerId(UUID.randomUUID()), "RemoteMate", hostServer)
        val target = NetworkGroupParticipant(PlayerId(player.uniqueId), player.name, localServer)
        val lobbyId = UUID.randomUUID()
        return CrossServerGroupMessage(
            messageId = "$lobbyId:offer:${player.uniqueId}",
            sourceServer = hostServer,
            type = GroupLobbyMessageType.OFFER,
            lobbyId = lobbyId,
            hostId = host.playerId,
            hostServer = hostServer,
            participants = listOf(host, teammate, target),
            layout = MultiplayerLayout.FREE_FOR_ALL,
            kitPolicy = kitPolicy,
            sharedKitId = sharedKitId,
            expiresAtEpochMillis = expiresAt,
            targetId = target.playerId,
        )
    }

    fun prepare(offer: CrossServerGroupMessage): CrossServerGroupMessage =
        offer.copy(
            messageId = "${offer.lobbyId}:prepare:${hostServer.value}",
            type = GroupLobbyMessageType.PREPARE,
            targetId = null,
        )

    fun cancel(offer: CrossServerGroupMessage): CrossServerGroupMessage =
        offer.copy(
            messageId = "${offer.lobbyId}:cancel:${hostServer.value}",
            type = GroupLobbyMessageType.CANCEL,
            targetId = null,
        )

    fun deliver(message: CrossServerGroupMessage) {
        hostBus.publish(message)
        val payload = hostRedis.getPublishedMessages().last { it.channel == CrossServerGroupBus.CHANNEL }.message
        localStorage.simulateExternalMessage(CrossServerGroupBus.CHANNEL, payload, hostServer.value)
        harness.paper.performTicks(2)
    }

    fun deliverWithWireExpiry(message: CrossServerGroupMessage, expiresAtEpochMillis: Long) {
        val encodable = message.copy(expiresAtEpochMillis = clock.millis() + 30_000L)
        hostBus.publish(encodable)
        val payload =
            JsonParser.parseString(
                hostRedis.getPublishedMessages().last { it.channel == CrossServerGroupBus.CHANNEL }.message,
            ).asJsonObject.apply {
                addProperty("expiresAtEpochMillis", expiresAtEpochMillis)
            }
        localStorage.simulateExternalMessage(CrossServerGroupBus.CHANNEL, payload.toString(), hostServer.value)
        harness.paper.performTicks(2)
    }

    fun responses(response: GroupLobbyResponse): List<CrossServerGroupMessage> =
        observed.filter {
            it.type == GroupLobbyMessageType.RESPONSE && it.sourceServer == localServer && it.response == response
        }

    override fun close() {
        gui.close()
        observation.close()
        localBus.close()
        hostBus.close()
    }
}

private class ControllablePublishRedis(
    private val delegate: InMemoryRedis,
) : RedisOperations by delegate {
    var failPublish: Boolean = false

    override fun publish(channel: String, message: String) {
        check(!failPublish) { "planned publish failure" }
        delegate.publish(channel, message)
    }
}

private fun PlayerMock.nextInvitationLobbyId(): UUID =
    UUID.fromString(
        requireNotNull(nextComponentMessage()).runCommands()
            .first { it.startsWith("/duel group open ") }
            .substringAfterLast(' '),
    )

private fun PlayerMock.nextPlainMessage(): String =
    PlainTextComponentSerializer.plainText().serialize(requireNotNull(nextComponentMessage()))
