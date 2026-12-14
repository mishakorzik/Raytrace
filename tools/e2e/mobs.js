// Hidden mobs against what a real client has (run by mobs.py, which builds the place and forwards the "CMD <command>" lines):
//   walls:  mobs hidden behind a wall that goes up and comes down, moved while hidden (sideways, up onto a platform, dropped from
//           four blocks), the viewer stepping past the wall, and a wall shorter than the hide delay;
//   rejoin: leaving and joining again with the mobs in view, after they were moved;
//   behind: joining while the mobs are behind the wall - they must not be sent, and must come back when the wall goes;
//   return: dying and respawning in the room, and a trip to the Nether and back - the mobs are there, and the wall still hides them;
//   cave:   walking down a tunnel into a sealed cave nobody has seen - its mobs appear only once in view.
// Every revealed mob is compared with the server's position; the client must not have a full block at its feet or head, and the
// cave mobs must stand on the real floor.
//   node mobs.js <host> <port> <version> [rounds]
const mineflayer = require('mineflayer');
const { Vec3 } = require('vec3');
const { say, populate, sleep } = require('./place');

const [host, port, version, roundsArg] = process.argv.slice(2);
const ROUNDS = Number(roundsArg || 24);
const cmd = (text) => console.log('CMD ' + text);
let bot = null;
let finished = false;
let pending = null;

function finish(result) {
  if (finished) return;
  finished = true;
  console.log('RESULT ' + JSON.stringify(result));
  setTimeout(() => {
    try { bot.quit(); } catch (e) { /* gone */ }
    setTimeout(() => process.exit(0), 1000);
  }, 500);
}

function connect() {
  const created = mineflayer.createBot({ host, port: Number(port), username: 'RtMover', version, auth: 'offline', hideErrors: false });
  created.on('messagestr', (text) => {
    if (!pending) return;
    const position = text.match(/\[(-?[\d.E-]+)d, (-?[\d.E-]+)d, (-?[\d.E-]+)d\]/);
    if (position || /No entity was found/.test(text) || /Unknown or incomplete command/.test(text)) {
      const resolve = pending;
      pending = null;
      resolve(position ? [Number(position[1]), Number(position[2]), Number(position[3])] : /Unknown/.test(text) ? 'unsupported' : null);
    }
  });
  created.on('kicked', (reason) => finish({ error: 'kicked: ' + JSON.stringify(reason) }));
  created.on('error', (error) => finish({ error: String(error) }));
  bot = created;
  return created;
}

// The server's position of the mob with this tag, read with /data (the bot is an operator). Folia has no /data: there the server
// puts a particle where the mob is, half a block up so its own floor cannot hide it - and a mob the viewer cannot see gives none.
let byParticle = false;

function dataPos(tag) {
  return new Promise((resolve) => {
    pending = resolve;
    say(bot, 'data get entity @e[tag=' + tag + ',limit=1] Pos');
    setTimeout(() => {
      if (pending === resolve) {
        pending = null;
        resolve(undefined);
      }
    }, 3000);
  });
}

function particlePos(tag) {
  return new Promise((resolve) => {
    const timer = setTimeout(() => {
      bot.removeListener('particle', onParticle);
      resolve(undefined);
    }, 3000);
    function onParticle(particle) {
      if (particle.name !== 'end_rod') return;
      clearTimeout(timer);
      bot.removeListener('particle', onParticle);
      resolve([particle.position.x, particle.position.y - 0.5, particle.position.z]);
    }
    bot.on('particle', onParticle);
    say(bot, 'execute as @e[tag=' + tag + ',limit=1] at @s run particle minecraft:end_rod ~ ~0.5 ~ 0 0 0 0 1 force RtMover');
  });
}

async function serverPos(tag) {
  if (!byParticle) {
    const position = await dataPos(tag);
    if (position !== 'unsupported') return position;
    byParticle = true;
  }
  return particlePos(tag);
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

const START = '134.5 -30 15.5 -90 0';
const OUTSIDE = '141.5 -30 15.5 -90 0';
const WALL_UP = 'fill 139 -30 1 139 -20 30 minecraft:stone';
const WALL_DOWN = 'fill 139 -30 1 139 -20 30 minecraft:air';
const PEN = (p) => p.x > 143 && p.x < 158 && p.z > 4 && p.z < 27;
const NEAR = (p) => p.x > 128 && p.x < 139;
const CAVE = (p) => p.x > 169 && p.x < 179 && p.z > 9 && p.z < 18 && p.y < -36;
const MOBS = [
  { tag: 'rtA', type: 'pig', tolerance: 0.15, region: PEN },
  { tag: 'rtB', type: 'armor_stand', tolerance: 0.15, region: PEN },
  { tag: 'rtC', type: 'cow', tolerance: 0.6, region: PEN },
];
const CAVE_MOBS = [
  { tag: 'rtP', type: 'pig', tolerance: 0.15, region: CAVE, floor: 'polished_andesite' },
  { tag: 'rtS', type: 'sheep', tolerance: 0.15, region: CAVE, floor: 'polished_andesite' },
  // Walks: judged only while the server has it in the chamber (round the bend of the tunnel it is rightly hidden).
  { tag: 'rtK', type: 'cow', tolerance: 0.6, region: CAVE, onlyIf: (server) => server[0] > 170 },
];
// Never hidden: the drift a visible walking mob has anyway, for comparison.
const BASELINE = { tag: 'rtE', type: 'cow', tolerance: 0.6, region: NEAR };
// Spots in plain view from both the start and the outside spot (the platform at z 20 - 22 hides what is behind it).
const GROUND = [[146.5, 8.5], [154.5, 14.5], [145.5, 16.5], [152.5, 15.5], [147.5, 12.5], [155.5, 15.5]];

const typed = (mob) => Object.values(bot.entities).filter((e) => e.name === mob.type && e.position && mob.region(e.position));
const inRegion = (region) => Object.values(bot.entities).filter((e) => ['pig', 'armor_stand', 'cow', 'sheep'].includes(e.name) && e.position && region(e.position));
const inPen = () => inRegion(PEN);
const fmt = (v) => [v.x, v.y, v.z].map((n) => n.toFixed(2));

function nearest(mob, server) {
  let best = null;
  for (const e of typed(mob)) {
    const d = Math.max(Math.abs(e.position.x - server[0]), Math.abs(e.position.y - server[1]), Math.abs(e.position.z - server[2]));
    if (!best || d < best.d) best = { e, d };
  }
  return best;
}

// A full block where the mob's feet or head are, on the client: a mob "inside a block".
function blockInside(position) {
  for (const dy of [0.2, 0.8]) {
    const block = bot.blockAt(new Vec3(position.x, position.y + dy, position.z));
    if (block && block.boundingBox === 'block') return block.name;
  }
  return null;
}

async function check(mob, label, failures, stats) {
  const server = await serverPos(mob.tag);
  if (!server) {
    // Without /data a hidden mob gives no position: one that may rightly be hidden is then not judged.
    if (!(byParticle && mob.onlyIf)) failures.push({ label, tag: mob.tag, problem: 'no position from the server for it' });
    return;
  }
  if (mob.onlyIf && !mob.onlyIf(server)) return;
  const found = nearest(mob, server);
  if (!found) {
    failures.push({ label, tag: mob.tag, problem: 'missing on the client', server: server.map((v) => v.toFixed(2)) });
    return;
  }
  stats.push({ tag: mob.tag, d: Number(found.d.toFixed(3)) });
  if (found.d > mob.tolerance) {
    failures.push({ label, tag: mob.tag, problem: 'position off by ' + found.d.toFixed(2), client: fmt(found.e.position), server: server.map((v) => v.toFixed(2)) });
  }
  const inside = blockInside(found.e.position);
  if (inside) {
    failures.push({ label, tag: mob.tag, problem: 'inside a block on the client', client: fmt(found.e.position), block: inside });
  }
  if (mob.floor) {
    const below = bot.blockAt(new Vec3(found.e.position.x, found.e.position.y - 0.5, found.e.position.z));
    if (!below || below.name !== mob.floor) {
      failures.push({ label, tag: mob.tag, problem: 'the floor under it is not the real one on the client', floor: below ? below.name : null });
    }
  }
}

// Milliseconds until each mob was on the client (missing: not within ms).
async function waitAll(mobs, ms) {
  const shown = Date.now();
  const appeared = {};
  while (Date.now() - shown < ms) {
    for (const mob of mobs) {
      if (appeared[mob.tag] === undefined && typed(mob).length > 0) appeared[mob.tag] = Date.now() - shown;
    }
    if (mobs.every((mob) => appeared[mob.tag] !== undefined)) break;
    await sleep(50);
  }
  return appeared;
}

// Runs the given commands, leaves and joins again. Returns the pen mobs sent at the join.
async function rejoin(before) {
  for (const text of before) say(bot, text);
  await sleep(1000);
  const old = bot;
  const ended = new Promise((resolve) => old.once('end', resolve));
  old.quit();
  await ended;
  await sleep(4000);
  const fresh = connect();
  const sent = [];
  fresh.on('entitySpawn', (e) => {
    if (e.position && ['pig', 'armor_stand', 'cow', 'sheep'].includes(e.name) && PEN(e.position)) sent.push(e.name);
  });
  await new Promise((resolve) => fresh.once('spawn', resolve));
  return sent;
}

// Walks towards (x, y, z) until stop(position) holds or the time runs out.
async function walk(x, y, z, stop, ms) {
  await bot.lookAt(new Vec3(x, y, z), true);
  bot.setControlState('forward', true);
  const started = Date.now();
  while (Date.now() - started < ms && !stop(bot.entity.position)) {
    await sleep(50);
  }
  bot.setControlState('forward', false);
  await sleep(300);
  return stop(bot.entity.position);
}

setTimeout(() => finish({ error: 'timed out' }), 1200000);

connect().once('spawn', async () => {
  if (!(await arrive(134.5, 15.5))) {
    finish({ error: 'never reached the room, at ' + bot.entity.position });
    return;
  }
  await populate(bot);
  await bot.look(-Math.PI / 2, -0.15, true);
  await sleep(6000);
  if (inPen().length !== 3) {
    finish({ error: 'the bot sees ' + inPen().length + ' mobs in the pen before any wall, expected 3' });
    return;
  }
  const failures = [];
  const stats = [];
  const baseline = [];
  const hideMs = [];
  const showMs = [];

  for (let round = 1; round <= ROUNDS; round++) {
    const variant = round % 4;
    const label = 'round ' + round + ' (' + ['short wall', 'moved on the ground', 'up on the platform', 'viewer steps out'][variant] + ')';
    cmd(WALL_UP);
    if (variant === 0) {
      // Shorter than the hide delay: the mobs must simply stay.
      await sleep(250);
    } else {
      const hideStart = Date.now();
      while (Date.now() - hideStart < 6000 && inPen().length > 0) {
        await sleep(50);
      }
      hideMs.push(Date.now() - hideStart);
      const leaked = inPen().map((e) => e.name);
      if (leaked.length > 0) {
        failures.push({ label, problem: 'still on the client 6 s after the wall went up', mobs: leaked });
      }
      const ground = GROUND[round % GROUND.length];
      const other = GROUND[(round + 3) % GROUND.length];
      if (variant === 2) {
        say(bot, 'tp @e[tag=rtA,limit=1] 148.5 -27 21.5');
      } else {
        say(bot, 'tp @e[tag=rtA,limit=1] ' + ground[0] + ' -30 ' + ground[1]);
      }
      // Dropped from four blocks up: it falls while hidden and lands before it is shown.
      say(bot, 'tp @e[tag=rtB,limit=1] ' + other[0] + ' -26 ' + other[1]);
      await sleep(1800);
    }
    if (variant === 3) {
      say(bot, 'tp @s ' + OUTSIDE);
    } else {
      cmd(WALL_DOWN);
    }
    const appeared = await waitAll(MOBS, 6000);
    if (variant !== 0) showMs.push(Math.max(...Object.values(appeared), 0));
    if (!MOBS.every((mob) => appeared[mob.tag] !== undefined)) {
      failures.push({ label, problem: 'not all mobs came back within 6 s', present: Object.keys(appeared) });
    }
    await sleep(1500);
    for (const mob of MOBS) {
      await check(mob, label, failures, stats);
    }
    await check(BASELINE, label + ' baseline', [], baseline);
    if (variant === 3) {
      say(bot, 'tp @s ' + START);
      cmd(WALL_DOWN);
      await sleep(2500);
    }
  }

  {
    const label = 'rejoin in view';
    cmd(WALL_DOWN);
    await rejoin(['tp @e[tag=rtA,limit=1] 152.5 -30 15.5', 'tp @e[tag=rtB,limit=1] 147.5 -30 12.5']);
    if (!(await arrive(134.5, 15.5))) failures.push({ label, problem: 'never got back to the room' });
    const appeared = await waitAll(MOBS, 8000);
    if (!MOBS.every((mob) => appeared[mob.tag] !== undefined)) failures.push({ label, problem: 'not all mobs were there within 8 s', appeared });
    await sleep(1500);
    for (const mob of MOBS) await check(mob, label, failures, stats);
  }

  {
    const label = 'join behind the wall';
    cmd(WALL_UP);
    await sleep(1000);
    const sent = await rejoin(['tp @e[tag=rtA,limit=1] 146.5 -30 8.5', 'tp @e[tag=rtB,limit=1] 154.5 -30 14.5']);
    if (!(await arrive(134.5, 15.5))) failures.push({ label, problem: 'never got back to the room' });
    await sleep(3000);
    if (sent.length > 0) failures.push({ label, problem: 'mobs behind the wall were sent at the join', mobs: sent });
    if (inPen().length > 0) failures.push({ label, problem: 'mobs behind the wall are on the client', mobs: inPen().map((e) => e.name) });
    cmd(WALL_DOWN);
    const appeared = await waitAll(MOBS, 6000);
    if (!MOBS.every((mob) => appeared[mob.tag] !== undefined)) failures.push({ label, problem: 'not all mobs came back within 6 s', appeared });
    await sleep(1500);
    for (const mob of MOBS) await check(mob, label, failures, stats);
  }

  // After a respawn and after a trip to the Nether the mobs must be back where the server has them, and the wall must still hide them.
  async function afterReturn(label) {
    if (!(await arrive(134.5, 15.5))) failures.push({ label, problem: 'never got back to the room', at: fmt(bot.entity.position) });
    const appeared = await waitAll(MOBS, 8000);
    if (!MOBS.every((mob) => appeared[mob.tag] !== undefined)) failures.push({ label, problem: 'not all mobs were there within 8 s', appeared });
    await sleep(1500);
    for (const mob of MOBS) await check(mob, label, failures, stats);
    cmd(WALL_UP);
    const hideStart = Date.now();
    while (Date.now() - hideStart < 6000 && inPen().length > 0) await sleep(50);
    if (inPen().length > 0) failures.push({ label, problem: 'the wall no longer hides the mobs', mobs: inPen().map((e) => e.name) });
    cmd(WALL_DOWN);
    const back = await waitAll(MOBS, 6000);
    if (!MOBS.every((mob) => back[mob.tag] !== undefined)) failures.push({ label, problem: 'not all mobs came back after the wall', appeared: back });
  }

  {
    const label = 'respawn';
    cmd(WALL_DOWN);
    say(bot, 'spawnpoint @s 134 -30 15');
    await sleep(1000);
    const respawned = new Promise((resolve) => bot.once('respawn', resolve));
    say(bot, 'kill @s');
    await Promise.race([respawned, sleep(15000)]);
    await afterReturn(label);
  }

  {
    const label = 'trip to the Nether';
    say(bot, 'gamemode creative');
    say(bot, 'execute in minecraft:the_nether run tp @s 0.5 128 0.5');
    await sleep(6000);
    say(bot, 'execute in minecraft:overworld run tp @s ' + START);
    say(bot, 'gamemode survival');
    await afterReturn(label);
  }

  {
    const label = 'cave';
    say(bot, 'tp @s 165.0 -40 4.0 0 0');
    if (!(await arrive(165.0, 4.0))) failures.push({ label, problem: 'never got to the tunnel' });
    await sleep(3000);
    let early = inRegion(CAVE).length > 0 ? inRegion(CAVE).map((e) => e.name) : null;
    const watch = setInterval(() => {
      if (!early && bot.entity.position.z < 12.5 && inRegion(CAVE).length > 0) early = inRegion(CAVE).map((e) => e.name);
    }, 50);
    const corner = await walk(165.0, -38.4, 30, (p) => p.z >= 13.6, 10000);
    clearInterval(watch);
    if (early) failures.push({ label, problem: 'cave mobs were on the client before the cave was in view', mobs: early });
    if (!corner) failures.push({ label, problem: 'did not reach the bend', at: fmt(bot.entity.position) });
    await bot.lookAt(new Vec3(176, -38.4, 14.0), true);
    const atBend = await waitAll([CAVE_MOBS[0]], 3000);
    if (atBend.rtP === undefined) failures.push({ label, problem: 'the pig in plain view from the bend did not appear' });
    const inside = await walk(180, -38.4, 14.0, (p) => p.x >= 172, 10000);
    if (!inside) failures.push({ label, problem: 'did not get into the cave', at: fmt(bot.entity.position) });
    await waitAll(CAVE_MOBS, 4000);
    await sleep(1500);
    for (const mob of CAVE_MOBS) await check(mob, label, failures, stats);
  }

  const worst = (list, tag) => Math.max(0, ...list.filter((s) => s.tag === tag).map((s) => s.d));
  const worstOff = {};
  for (const mob of MOBS.concat(CAVE_MOBS)) worstOff[mob.tag] = worst(stats, mob.tag);
  worstOff.visibleCow = worst(baseline, 'rtE');
  finish({ failures, worstOff, hideMs, showMs });
});
