// The caged crystals of the End (run by mobs.py --end). A spectator, RtTruth, is exempt from the mask and gets the End as it is; it
// finds a pillar with a cage of iron bars on top. The test bot looks at that cage from the island below, then from beside it at its
// height. The cage, the fire in it and the pillar top must be what they are on its client, the light around the cage the light the
// server has there (no glow from a fire the bot is shown as end stone), and the crystal in view from beside the cage.
//   node end.js <host> <port> <version>
const mineflayer = require('mineflayer');
const { Vec3 } = require('vec3');
const { say, sleep } = require('./place');
const { track } = require('./rawlight');

const [host, port, version] = process.argv.slice(2);
let bot = null;
let truth = null;

function finish(result) {
  console.log('RESULT ' + JSON.stringify(result));
  setTimeout(() => {
    for (const client of [bot, truth]) {
      try { client.quit(); } catch (e) { /* gone */ }
    }
    setTimeout(() => process.exit(0), 1000);
  }, 500);
}

setTimeout(() => finish({ error: 'timed out' }), 600000);
process.on('uncaughtException', (error) => finish({ error: String(error && error.stack || error) }));
process.on('unhandledRejection', (error) => finish({ error: String(error && error.stack || error) }));

function connect(name) {
  const client = mineflayer.createBot({ host, port: Number(port), username: name, version, auth: 'offline', hideErrors: false });
  client.on('kicked', (reason) => finish({ error: name + ' kicked: ' + JSON.stringify(reason) }));
  client.on('error', (error) => finish({ error: name + ': ' + String(error) }));
  return client;
}

async function near(client, x, y, z) {
  const started = Date.now();
  while (Date.now() - started < 60000) {
    const p = client.entity && client.entity.position;
    if (p && Math.abs(p.x - x) < 1.5 && Math.abs(p.y - y) < 3 && Math.abs(p.z - z) < 1.5) return true;
    await sleep(250);
  }
  return false;
}

const OPEN = new Set(['air', 'cave_air', 'iron_bars', 'fire']);

// Whether a block of the true world has air, bars or fire next to it.
function exposed(x, y, z) {
  for (const [dx, dy, dz] of [[1, 0, 0], [-1, 0, 0], [0, 1, 0], [0, -1, 0], [0, 0, 1], [0, 0, -1]]) {
    if (OPEN.has(nameAt(truth, x + dx, y + dy, z + dz))) return true;
  }
  return false;
}

function nameAt(client, x, y, z) {
  const block = client.blockAt(new Vec3(x, y, z));
  return block ? block.name : null;
}

bot = connect('RtMover');
const lightOf = { bot: track(bot._client, () => bot.game.minY) };
// Chunks the bot really got: mineflayer makes an empty column for a light update that comes before its chunk.
const chunksIn = new Set();
bot._client.on('map_chunk', (packet) => chunksIn.add(packet.x + ',' + packet.z));
bot._client.on('unload_chunk', (packet) => chunksIn.delete(packet.chunkX + ',' + packet.chunkZ));
bot._client.on('respawn', () => chunksIn.clear());
bot.once('spawn', async () => {
  await sleep(3000);
  truth = connect('RtTruth');
  lightOf.truth = track(truth._client, () => truth.game.minY);
  await new Promise((resolve) => truth.once('spawn', resolve));
  await sleep(2000);
  say(truth, 'gamemode spectator');
  await sleep(1500);
  say(truth, 'execute in minecraft:the_end run tp @s 0.5 110 0.5');
  if (!(await near(truth, 0.5, 110, 0.5))) {
    finish({ error: 'the spectator never got to the End' });
    return;
  }
  await sleep(8000);
  const bars = truth.findBlocks({ matching: (block) => block && block.name === 'iron_bars', maxDistance: 70, count: 400 });
  if (bars.length === 0) {
    finish({ error: 'no cage of iron bars in the End' });
    return;
  }
  // The first cage: the bars within 3 blocks of the first one found.
  const first = bars[0];
  const cage = bars.filter((p) => Math.abs(p.x - first.x) <= 4 && Math.abs(p.z - first.z) <= 4);
  const minX = Math.min(...cage.map((p) => p.x));
  const maxX = Math.max(...cage.map((p) => p.x));
  const minZ = Math.min(...cage.map((p) => p.z));
  const maxZ = Math.max(...cage.map((p) => p.z));
  const minY = Math.min(...cage.map((p) => p.y));
  const maxY = Math.max(...cage.map((p) => p.y));
  const cx = Math.floor((minX + maxX) / 2);
  const cz = Math.floor((minZ + maxZ) / 2);
  // The ground of the island a dozen blocks off the pillar.
  let groundY = minY;
  for (let y = minY; y > 0; y--) {
    const name = nameAt(truth, cx + 45, y, cz);
    if (name && name !== 'air') {
      groundY = y;
      break;
    }
  }
  const result = { cage: { x: cx, z: cz, from: minY, to: maxY, bars: cage.length }, views: [], failures: [] };

  say(bot, 'gamemode creative');
  const views = [
    // Far off first, while nothing of the cage has been earned.
    { name: 'from far off on the island', at: [cx + 45.5, groundY + 2, cz + 0.5] },
    { name: 'from the island below', at: [cx + 12.5, groundY + 2, cz + 0.5] },
    { name: 'from beside the cage', at: [cx + 16.5, minY + 1, cz + 0.5] },
  ];
  for (const view of views) {
    const [x, y, z] = view.at;
    say(bot, 'execute in minecraft:the_end run tp @s ' + x + ' ' + y + ' ' + z);
    if (!(await near(bot, x, y, z))) {
      result.failures.push({ view: view.name, problem: 'never got there' });
      continue;
    }
    bot.creative.startFlying();
    // Right on arrival - before any scan of the bot reached the cage, as far-off players keep seeing it - then looking away, then at it.
    const arrived = Date.now();
    const loaded = () => {
      for (let bx = minX - 3; bx <= maxX + 3; bx++) {
        for (let bz = minZ - 3; bz <= maxZ + 3; bz++) {
          if (!chunksIn.has((bx >> 4) + ',' + (bz >> 4))) return false;
        }
      }
      return true;
    };
    while (Date.now() - arrived < 10000 && !loaded()) await sleep(50);
    // The chunk packets of this tick are handled before the next look.
    await sleep(100);
    for (const stage of ['on arrival', 'looking away', 'looking at it']) {
      if (stage === 'on arrival') {
        // as it came
      } else if (stage === 'looking away') {
        await bot.lookAt(new Vec3(x + 40, y - 10, z), true);
      } else {
        await bot.lookAt(new Vec3(cx + 0.5, (minY + maxY) / 2 + 0.5, cz + 0.5), true);
      }
      await sleep(stage === 'on arrival' ? 0 : stage === 'looking away' ? 6000 : 10000);
      const blocks = [];
      const light = [];
      for (let bx = minX - 3; bx <= maxX + 3; bx++) {
        for (let bz = minZ - 3; bz <= maxZ + 3; bz++) {
          for (let by = minY - 1; by <= maxY + 3; by++) {
            const real = nameAt(truth, bx, by, bz);
            const shown = nameAt(bot, bx, by, bz);
            const inCage = bx >= minX && bx <= maxX && bz >= minZ && bz <= maxZ && by <= maxY;
            // Only what can be seen: a block with air (or bars, or fire) on some side. One walled in all round is rightly fake.
            if (inCage && real !== shown && exposed(bx, by, bz)) blocks.push({ x: bx, y: by, z: bz, real, shown });
            if (real === 'air' && !inCage) {
              const realLight = lightOf.truth('block', bx, by, bz);
              const shownLight = lightOf.bot('block', bx, by, bz);
              if (realLight !== undefined && (shownLight || 0) !== realLight) light.push({ x: bx, y: by, z: bz, real: realLight, shown: shownLight });
            }
          }
        }
      }
      const crystal = Object.values(bot.entities).some((e) => e.name === 'end_crystal' && e.position && Math.abs(e.position.x - (cx + 0.5)) < 3 && Math.abs(e.position.z - (cz + 0.5)) < 3);
      // Lit open air around the cage: around a cage shown as something else, a glow coming out of fake blocks.
      let litAround = 0;
      for (let bx = minX - 2; bx <= maxX + 2; bx++) {
        for (let bz = minZ - 2; bz <= maxZ + 2; bz++) {
          for (let by = minY; by <= maxY + 2; by++) {
            const inCage = bx >= minX && bx <= maxX && bz >= minZ && bz <= maxZ && by <= maxY;
            if (!inCage && nameAt(bot, bx, by, bz) === 'air' && (lightOf.bot('block', bx, by, bz) || 0) > 0) litAround++;
          }
        }
      }
      const shownCage = [...new Set(blocks.map((b) => b.shown))];
      result.views.push({ view: view.name, stage, cageBlocksWrong: blocks.length, shownAs: shownCage, lightDiffers: light.length, litAirAround: litAround, crystalOnClient: crystal });
      for (const wrong of blocks.slice(0, 3)) result.failures.push({ view: view.name, stage, problem: 'the cage is not what it is on the client', ...wrong });
      if (blocks.length > 0 && litAround > 0) result.failures.push({ view: view.name, stage, problem: 'the air around a cage shown as ' + shownCage.join('/') + ' glows', litAir: litAround });
      if (view.name === 'from beside the cage' && stage === 'looking at it' && !crystal) result.failures.push({ view: view.name, problem: 'the crystal in plain view through the bars is not on the client' });
    }
  }  say(bot, 'gamemode survival');
  finish(result);
});
