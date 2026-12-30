import { expect } from '@drownek/plugwright';
import { randomUUID } from 'node:crypto';
import assert from 'node:assert/strict';
import nbt from 'prismarine-nbt';

export async function isolateCombatWorld(player, server) {
  server.execute('minecraft:gamerule minecraft:spawn_mobs false');
  const ready = `duel-world-ready-${randomUUID()}`;
  server.execute(
    `minecraft:execute unless entity @e[type=minecraft:slime] run minecraft:tellraw ${player.username} {"text":"${ready}"}`,
  );
  await expect(player).toHaveReceivedMessage(ready);
}

function eliminationAction(value) {
  if (!value || typeof value !== 'object') return undefined;
  if (value.action?.id?.endsWith('/elimination') && value.label) return value.action.id;
  for (const child of Object.values(value)) {
    const id = eliminationAction(child);
    if (id) return id;
  }
}

export async function invite(player, opponent, loadout = 'Own inventory') {
  const sent = player.messageBuffer.length;
  const received = opponent.messageBuffer.length;
  // Paper can accept connections while the asynchronous plugin bootstrap is still preparing.
  // Opening this first menu is read-only; no challenge exists until the final Rules click below.
  const client = player.bot._client;
  let elimination;
  const receive = ({ dialog }) => {
    if (dialog.data) elimination = eliminationAction(nbt.simplify(dialog.data));
  };
  client.on('show_dialog', receive);
  try {
    for (let attempt = 0; attempt < 15 && !elimination; attempt++) {
      player.chat(`/duel ${opponent.username}`);
      for (let tick = 0; tick < 20 && !elimination; tick++) await player.bot.waitForTicks(1);
    }
    assert.ok(elimination, 'The target command must open the native objective chooser');
    client.write('custom_click_action', { id: elimination, nbt: { type: 'end' } });
  } finally { client.off('show_dialog', receive); }
  const loadouts = await player.gui({ title: /Loadout/ });
  await loadouts.locator(i => i.getDisplayName().includes(loadout)).click();
  const rules = await player.gui({ title: /Rules/ });
  await rules.locator(i => i.getDisplayName().includes('Send challenge')).click();
  await expect(player).toHaveReceivedMessage(`Challenge sent to ${opponent.username}`, { since: sent });
  await expect(opponent).toHaveReceivedMessage(`${player.username} offers you a duel`, { since: received });
}
