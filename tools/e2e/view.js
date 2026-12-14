// Everything in view must be real (run by mobs.py --view). A whole chunk of natural terrain (x 400 - 415, z 400 - 415) is dug out
// down to y -58 far from anyone, so its walls, caves and the lava at its bottom are as the world made them. A second bot, RtTruth,
// is a spectator - exempt from the mask - and gets the world as it is. The test bot hovers over the shaft, looks down and keeps
// still; then every block it can see (a face of it reachable from its eye through air in the true world) must be the real block
// on its client, not the fake one. Blocks it sees wrongly are then aimed at one by one, as a player would.
//   node view.js <host> <port> <version>
const mineflayer = require('mineflayer');
const { Vec3 } = require('vec3');
const { say, sleep } = require('./place');

const [host, port, version] = process.argv.slice(2);
let EYE = new Vec3(408.5, 40 + 1.62, 408.5);
const REGION = { minX: 398, maxX: 417, minZ: 398, maxZ: 417, minY: -64, maxY: 39 };
const SEE_THROUGH = new Set(['air', 'cave_air', 'void_air']);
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

async function arrive(client, x, z) {
  const started = Date.now();
  while (Date.now() - started < 60000) {
    const p = client.entity && client.entity.position;
    if (p && Math.abs(p.x - x) < 1 && Math.abs(p.z - z) < 1) return true;
    await sleep(250);
  }
  return false;
}

function connect(name) {
  const client = mineflayer.createBot({ host, port: Number(port), username: name, version, auth: 'offline', hideErrors: false });
  client.on('kicked', (reason) => finish({ error: name + ' kicked: ' + JSON.stringify(reason) }));
  client.on('error', (error) => finish({ error: name + ': ' + String(error) }));
  return client;
}

function trueName(x, y, z) {
  const block = truth.blockAt(new Vec3(x, y, z));
  return block ? block.name : null;
}

// Whether the segment from the eye to (tx, ty, tz) crosses nothing but see-through blocks in the true world (the end excluded).
function clear(tx, ty, tz) {
  const dx = tx - EYE.x;
  const dy = ty - EYE.y;
  const dz = tz - EYE.z;
  const length = Math.sqrt(dx * dx + dy * dy + dz * dz);
  const steps = Math.ceil(length * 4);
  let last = '';
  for (let i = 1; i < steps; i++) {
    const t = i / steps;
    const x = Math.floor(EYE.x + dx * t);
    const y = Math.floor(EYE.y + dy * t);
    const z = Math.floor(EYE.z + dz * t);
    const key = x + ',' + y + ',' + z;
    if (key === last) continue;
    last = key;
    if (x === Math.floor(tx) && y === Math.floor(ty) && z === Math.floor(tz)) continue;
    const name = trueName(x, y, z);
    if (name === null || !SEE_THROUGH.has(name)) return false;
  }
  return true;
}

const FACES = [[1, 0, 0], [-1, 0, 0], [0, 1, 0], [0, -1, 0], [0, 0, 1], [0, 0, -1]];
const FACE_POINTS = [[0.5, 0.5], [0.15, 0.15], [0.85, 0.15], [0.15, 0.85], [0.85, 0.85]];

// Blocks of the region the eye sees a face of, in the true world.
function visibleBlocks() {
  const seen = [];
  for (let x = REGION.minX; x <= REGION.maxX; x++) {
    for (let z = REGION.minZ; z <= REGION.maxZ; z++) {
      for (let y = REGION.minY; y <= REGION.maxY; y++) {
        const name = trueName(x, y, z);
        if (name === null || SEE_THROUGH.has(name)) continue;
        for (const [fx, fy, fz] of FACES) {
          // Only faces turned towards the eye, with see-through on the other side.
          const toward = fx * (EYE.x - (x + 0.5)) + fy * (EYE.y - (y + 0.5)) + fz * (EYE.z - (z + 0.5));
          if (toward <= 0.5) continue;
          const other = trueName(x + fx, y + fy, z + fz);
          if (other === null || !SEE_THROUGH.has(other)) continue;
          // The middle of that face and four points near its corners, a hair outside the block: a block seen only in part is
          // seen as well.
          let visible = false;
          for (const [a, b] of FACE_POINTS) {
            const px = fx !== 0 ? x + 0.5 + fx * 0.51 : x + a;
            const py = fy !== 0 ? y + 0.5 + fy * 0.51 : y + (fx !== 0 ? a : b);
            const pz = fz !== 0 ? z + 0.5 + fz * 0.51 : z + b;
            if (clear(px, py, pz)) {
              visible = true;
              break;
            }
          }
          if (visible) {
            seen.push([x, y, z, name]);
            break;
          }
        }
      }
    }
  }
  return seen;
}

function wrong(seen) {
  const out = [];
  for (const [x, y, z, name] of seen) {
    const block = bot.blockAt(new Vec3(x, y, z));
    const has = block ? block.name : null;
    if (has !== name) out.push({ x, y, z, real: name, client: has });
  }
  return out;
}

bot = connect('RtMover');
bot.once('spawn', async () => {
  if (!(await arrive(bot, 134.5, 15.5))) {
    finish({ error: 'never reached the room' });
    return;
  }
  // The truth: a spectator, sent the shaft only once it is one.
  truth = connect('RtTruth');
  await new Promise((resolve) => truth.once('spawn', resolve));
  await sleep(2000);
  say(truth, 'gamemode spectator');
  await sleep(1500);
  say(truth, 'tp @s 408.5 40 400.5');
  if (!(await arrive(truth, 408.5, 400.5))) {
    finish({ error: 'the spectator never got to the shaft' });
    return;
  }
  // Let the lava that ran into the shaft settle, and the spectator get every chunk.
  await sleep(20000);

  say(bot, 'gamemode creative');
  const phases = [
    // Over the middle, looking straight down and keeping still.
    { name: 'still over the middle', at: [408.5, 40, 408.5], look: [408.5, -58, 408.5], wobble: 0 },
    // From a corner, looking across to the far bottom corner, the view moving a little all the time as a player's does.
    { name: 'from a corner, moving the view', at: [401.5, 30, 401.5], look: [414.5, -58, 414.5], wobble: 4 },
    // Over the middle again, the view moving.
    { name: 'over the middle, moving the view', at: [408.5, 40, 408.5], look: [411.5, -58, 405.5], wobble: 6 },
    // High up, while lava starts to run down a wall and spreads over the bottom: what it reaches must turn real as it comes.
    { name: 'high up, lava running down a wall', at: [404.5, 80, 404.5], look: [409.5, -58, 409.5], wobble: 3, lava: [399, -10, 410], watch: 90000 },
  ];
  const result = { phases: [], failures: [] };
  for (const phase of phases) {
    // Away first, so the client drops the shaft and gets it masked afresh.
    say(bot, 'tp @s 134.5 -30 15.5');
    await arrive(bot, 134.5, 15.5);
    await sleep(6000);
    const [x, y, z] = phase.at;
    say(bot, 'tp @s ' + x + ' ' + y + ' ' + z);
    if (!(await arrive(bot, x, z))) {
      result.failures.push({ phase: phase.name, problem: 'never got there' });
      continue;
    }
    bot.creative.startFlying();
    EYE = new Vec3(x, y + 1.62, z);
    const target = new Vec3(...phase.look);
    if (phase.lava) {
      await sleep(8000);
      say(bot, 'setblock ' + phase.lava.join(' ') + ' minecraft:lava');
    }
    const started = Date.now();
    while (Date.now() - started < (phase.watch || 25000)) {
      const jitter = () => (Math.random() - 0.5) * 2 * phase.wobble;
      await bot.lookAt(target.offset(jitter(), 0, jitter()), true);
      await sleep(phase.wobble > 0 ? 300 : 5000);
    }
    await bot.lookAt(target, true);
    await sleep(1000);
    const seen = visibleBlocks();
    const missed = wrong(seen);
    const aimed = [];
    for (const spot of missed.slice(0, 8)) {
      await bot.lookAt(new Vec3(spot.x + 0.5, spot.y + 0.5, spot.z + 0.5), true);
      await sleep(1500);
      const block = bot.blockAt(new Vec3(spot.x, spot.y, spot.z));
      aimed.push({ x: spot.x, y: spot.y, z: spot.z, afterAim: block ? block.name : null });
    }
    result.phases.push({ phase: phase.name, visible: seen.length, missed: missed.length, aimed });
    for (const spot of missed) result.failures.push({ phase: phase.name, problem: 'in view but fake on the client', ...spot });
  }
  say(bot, 'gamemode survival');
  finish(result);
});