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

function dialogAction(value, match) {
  if (!value || typeof value !== 'object') return undefined;
  if (value.action?.id && value.label && match(value.action.id, value.label)) return value.action.id;
  for (const child of Object.values(value)) {
    const id = dialogAction(child, match);
    if (id) return id;
  }
}

export async function invite(player, opponent, loadout = 'Own inventory') {
  const sent = player.messageBuffer.length;
  const received = opponent.messageBuffer.length;
  const client = player.bot._client;
  let screen;
  const receive = ({ dialog }) => { screen = dialog.data && nbt.simplify(dialog.data); };
  const button = name => id => id.endsWith(`/${name}`);
  const click = async (match, description) => {
    for (let tick = 0; tick < 100 && !dialogAction(screen, match); tick++) await player.bot.waitForTicks(1);
    const id = dialogAction(screen, match);
    assert.ok(id, `Missing native action: ${description}`);
    screen = undefined;
    client.write('custom_click_action', { id, nbt: { type: 'end' } });
  };
  client.on('show_dialog', receive);
  try {
    // Bootstrap may still be preparing. Only the read-only entry command may be retried.
    const objective = button('elimination');
    for (let attempt = 0; attempt < 15 && !dialogAction(screen, objective); attempt++) {
      player.chat(`/duel ${opponent.username}`);
      for (let tick = 0; tick < 20 && !dialogAction(screen, objective); tick++) await player.bot.waitForTicks(1);
    }
    await click(objective, 'elimination');
    const equipment = loadout === 'Own inventory' ? button('own')
      : (id, label) => /\/kit_\d+$/.test(id) && JSON.stringify(label).includes(loadout);
    await click(equipment, loadout);
    await click(button('combat'), 'combat rules');
    await click(button('exit'), 'return to the same draft');
    await click(button('send'), 'send challenge');
  } finally { client.off('show_dialog', receive); }
  await expect(player).toHaveReceivedMessage(`Challenge sent to ${opponent.username}`, { since: sent });
  await expect(opponent).toHaveReceivedMessage(`${player.username} offers you a duel`, { since: received });
}
