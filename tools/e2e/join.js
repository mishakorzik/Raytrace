// What a joining client is sent before anything was in view (run by mobs.py --join): it joins once to stand in the room, leaves,
// the wall goes up, and it joins again into chunks that are already loaded. The sealed cave, the tunnel and the stone must come
// as fake blocks, and no mob behind the wall or in the cave may be sent.
//   node join.js <host> <port> <version>
const mineflayer = require('mineflayer');
const { Vec3 } = require('vec3');
const { populate, sleep } = require('./place');

const [host, port, version] = process.argv.slice(2);
const cmd = (text) => console.log('CMD ' + text);
const PEN = (p) => p.x > 143 && p.x < 158 && p.z > 4 && p.z < 27;
const CAVE = (p) => p.x > 163 && p.x < 179 && p.z > 2 && p.z < 18 && p.y < -36;
// Blocks the client must not have as they really are: [x, y, z, real block].
const SPOTS = {
  caveFloor: [175, -41, 13, 'polished_andesite'],
  caveAir: [175, -39, 13, 'air'],
  tunnelAir: [164, -40, 8, 'air'],
  stoneBehindWall: [150, -40, 15, 'stone'],
  stoneDeep: [140, -44, 20, 'stone'],
};
let bot = null;

function finish(result) {
  console.log('RESULT ' + JSON.stringify(result));
  setTimeout(() => {
    try { bot.quit(); } catch (e) { /* gone */ }
    setTimeout(() => process.exit(0), 1000);
  }, 500);
}

function connect() {
  bot = mineflayer.createBot({ host, port: Number(port), username: 'RtMover', version, auth: 'offline', hideErrors: false });
  bot.on('kicked', (reason) => finish({ error: 'kicked: ' + JSON.stringify(reason) }));
  bot.on('error', (error) => finish({ error: String(error) }));
  return bot;
}

async function arrive(x, z) {
  const started = Date.now();
  while (Date.now() - started < 60000) {
    const p = bot.entity && bot.entity.position;
    if (p && Math.abs(p.x - x) < 1 && Math.abs(p.z - z) < 1) return true;
    await sleep(250);
  }
  return false;
}

setTimeout(() => finish({ error: 'timed out' }), 300000);

connect().once('spawn', async () => {
  if (!(await arrive(134.5, 15.5))) {
    finish({ error: 'never reached the room' });
    return;
  }
  await populate(bot);
  await sleep(4000);
  cmd('fill 139 -30 1 139 -20 30 minecraft:stone');
  await sleep(1500);
  const ended = new Promise((resolve) => bot.once('end', resolve));
  bot.quit();
  await ended;
  await sleep(3000);
  const sent = [];
  connect();
  bot.on('entitySpawn', (e) => {
    if (e.position && ['pig', 'armor_stand', 'cow', 'sheep'].includes(e.name) && (PEN(e.position) || CAVE(e.position))) {
      sent.push(e.name + (PEN(e.position) ? ' behind the wall' : ' in the cave'));
    }
  });
  await new Promise((resolve) => bot.once('spawn', resolve));
  await sleep(2500);
  const failures = [];
  const blocks = {};
  for (const [name, [x, y, z, real]] of Object.entries(SPOTS)) {
    const block = bot.blockAt(new Vec3(x, y, z));
    blocks[name] = block ? block.name : null;
    if (!block) {
      failures.push({ problem: 'the client has no chunk there, so nothing was checked', spot: name });
    } else if (block.name === real) {
      failures.push({ problem: 'the client has the real block', spot: name, block: block.name });
    }
  }
  if (sent.length > 0) failures.push({ problem: 'hidden mobs were sent at the join', mobs: sent });
  finish({ failures, blocks });
});
