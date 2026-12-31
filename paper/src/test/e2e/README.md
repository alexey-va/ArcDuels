# Real Paper match tests

GitHub Actions runs `TEST_TIMEOUT=120000 bash ../arc-core/.github/actions/paper-e2e/run.sh paper/build/plugwright --shared-client :paper:plugwrightTest` on
Java 25 with Paper 26.3, Node 22.14.0 and Plugwright 2.0.4. The shared
`paper-e2e` action pins the server and runtime dependencies. Mineflayer uses
Minecraft 26.3 protocol 777. A disposable
MySQL 8.4 service uses the synthetic credentials in `fixtures/config.yml`.
The plugin applies its real migrations and persists both inventories before
starting a match. Redis is unnecessary for these same-server matches.

The fixture has one enabled arena on the flat world's grass surface at y=-60.
Players return to their original locations after the normal countdown and
celebration. Every invitation uses the real objective, equipment and rules dialogs, opens
combat settings and returns via the native footer before sending. Three
invitation scenarios cover decline, cancellation and expiry.
Three match scenarios cover:

- Classic kit selection, acceptance, real melee damage and elimination, exact
  original inventories (including custom data, armor and offhand), XP and position recovery.
- Own-inventory acceptance, consuming a golden apple and forfeiting; recovery
  preserves the consumption instead of refunding the item.
- Disconnecting during a kit fight, reconnecting with the original inventory,
  then adding a new item and verifying it survives a second reconnect after recovery discovery finishes.

All matches use the same arena sequentially, proving it becomes available again.
CI requires all six scenarios to pass and verifies the version in the Paper log.
After Paper shuts down, CI checks three durable results with the corresponding
end reasons, six archived player snapshots (four with inventory replacement),
and zero pending snapshots. Skipped or silently failed match tests cannot satisfy
these database assertions. Fast JVM and MySQL/Redis integration suites remain
separate jobs; Paper logs are retained on every outcome.

Paper binds to localhost:25565 and recreates its world/plugin data beneath
`paper/build/plugwright`. The database must also be disposable and empty for
each full run. Run this stateful fixture in GitHub CI; do not start local
Docker/Testcontainers or connect it to a managed database. Cross-server
HuskSync/Redis transfers, server-crash recovery and other objectives are not
covered by this same-server suite.

Player-visible particle rendering requires a separate check in a Minecraft client.
