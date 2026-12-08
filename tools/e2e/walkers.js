// End-to-end check of hidden mobs that keep walking (mineflayer). servertest.py --walk builds a room with a pen of four pigs and
// starts this bot; the console then raises and lowers a wall between the bot and the pen (WALL_UP n / WALL_DOWN n).
//
//   node walkers.js <host> <port> <version> [rounds]
//
// The room (inside a box of stone from y -45 to -15, x 64 to 95, z 0 to 31):
//   room   air x 65..94, y -30..-20, z 1..30; the bot stands at 70.5 -30 15.5 looking east
//   pen    glass ring two high around x 80..88, z 10..20, four pigs walking in it
//   wall   stone at x 75, z 1..30, from the floor to the ceiling, raised and lowered by the console
// While the wall is up the pigs are hidden and walk on. After it is lowered every pig must be back on the client, each where the
// server has it (asked with /data, so the bot is made operator). Hides are long and short in turn. ROUND n and RESULT report.
const mineflayer = require('mineflayer');

const [host, port, version, roundsArg] = process.argv.slice(2);
const ROUNDS = Number(roundsArg || 6);
const PIGS = 4;
// Further than a pig walks between two position updates, and than it goes while one /data answer is on its way.
const TOLERANCE = 0.6;
const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
const bot = mineflayer.createBot({ host, port: Number(port), username: 'RtWalker', version, auth: 'offline', hideErrors: false });
let finished = false;

function finish(result) {
  if (finished) return;
  finished = true;
  console.log('RESULT ' + JSON.stringify(result));
  setTimeout(() => {
    try { bot.quit(); } catch (e) { /* already gone */ }
    setTimeout(() => process.exit(0), 1000);
  }, 500);
}

// The answer to "/data get entity <uuid> Pos": [x, y, z], or null when the server has no such entity.
let pending = null;
bot.on('messagestr', (text) => {
  if (!pending) return;
  const position = text.match(/\[(-?[\d.E-]+)d, (-?[\d.E-]+)d, (-?[\d.E-]+)d\]/);
  if (position || /No entity was found/.test(text)) {
    const resolve = pending;
    pending = null;
    resolve(position ? [Number(position[1]), Number(position[2]), Number(position[3])] : null);
  }
});

function serverPosition(uuid) {
  return new Promise((resolve) => {
    pending = resolve;
    bot.chat('/data get entity ' + uuid + ' Pos');
    setTimeout(() => {
      if (pending === resolve) {
        pending = null;
        resolve(undefined);
      }
    }, 3000);
  });
}

// Only the pen's pigs: the cave of bot.js (--e2e in the same server) has pigs of its own.
const pigs = () => Object.values(bot.entities).filter((e) => e.name === 'pig' && e.position.x > 78 && e.position.x < 90 && e.position.z > 8 && e.position.z < 22);

bot.on('kicked', (reason) => finish({ error: 'kicked: ' + JSON.stringify(reason) }));
bot.on('error', (error) => finish({ error: String(error) }));
setTimeout(() => finish({ error: 'timed out' }), 300000);

bot.once('spawn', async () => {
  const started = Date.now();
  while (Date.now() - started < 60000) {
    const p = bot.entity.position;
    if (Math.abs(p.x - 70.5) < 1 && Math.abs(p.z - 15.5) < 1 && p.y > -31 && p.y < -24) break;
    await sleep(250);
  }
  const p = bot.entity.position;
  if (!(Math.abs(p.x - 70.5) < 1 && Math.abs(p.z - 15.5) < 1)) {
    finish({ error: 'never reached the room, at ' + p });
    return;
  }
  await bot.look(-Math.PI / 2, -0.2, true);
  await sleep(6000);
  if (pigs().length !== PIGS) {
    finish({ error: 'the bot sees ' + pigs().length + ' pigs before any wall, expected ' + PIGS });
    return;
  }
  const failures = [];
  for (let round = 1; round <= ROUNDS; round++) {
    console.log('WALL_UP ' + round);
    // Long enough to hide them all and let them walk on, or only just past the hide delay.
    await sleep(round % 2 === 1 ? 7000 : 1500);
    console.log('WALL_DOWN ' + round);
    await sleep(3500);
    const seen = pigs();
    const off = [];
    for (const pig of seen) {
      const truth = await serverPosition(pig.uuid);
      if (!truth) {
        off.push({ uuid: pig.uuid, server: String(truth) });
        continue;
      }
      const c = pig.position;
      const distance = Math.max(Math.abs(c.x - truth[0]), Math.abs(c.y - truth[1]), Math.abs(c.z - truth[2]));
      if (distance > TOLERANCE) {
        off.push({ client: [c.x, c.y, c.z].map((v) => v.toFixed(2)), server: truth.map((v) => v.toFixed(2)) });
      }
    }
    const entry = { round, seen: seen.length, off };
    console.log('ROUND ' + JSON.stringify(entry));
    if (seen.length !== PIGS || off.length > 0) failures.push(entry);
  }
  finish({ rounds: ROUNDS, failures });
});
