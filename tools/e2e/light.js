// The light of terrain that turns real while the viewer looks at it (run by mobs.py --light). The client gets the light of every
// block it sees as fake as zero; once that terrain turns real, it must get the light the server has there. The light is read from
// the packets as the server sent them (rawlight.js).
//   cave:  the sealed cave of the test place, with a glowstone in its ceiling: dark on the client until the bot walks in, then lit;
//   shaft: a whole chunk dug out from the sky down to the bedrock (x 193 - 206, z 1 - 14, inside stone walls) while nobody looked;
//          hovering in it the bot looks down, and the shaft's air must carry the sky light.
//   node light.js <host> <port> <version>
const mineflayer = require('mineflayer');
const { Vec3 } = require('vec3');
const { say, sleep } = require('./place');
const { track } = require('./rawlight');

const [host, port, version] = process.argv.slice(2);
// Air of the cave next to the glowstone at (174, -38, 13), with the block light the server gives it.
const CAVE_AIR = [[174, -39, 13, 14], [174, -40, 13, 13], [172, -39, 13, 12], [176, -40, 15, 9]];
// Air of the shaft: [x, z] at every depth listed.
const SHAFT_COLUMNS = [[199, 7], [193, 7], [206, 14]];
const SHAFT_DEPTHS = [40, 10, 0, -20, -40, -55];
let bot = null;
let light = null;

function finish(result) {
  console.log('RESULT ' + JSON.stringify(result));
  setTimeout(() => {
    try { bot.quit(); } catch (e) { /* gone */ }
    setTimeout(() => process.exit(0), 1000);
  }, 500);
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

async function walk(x, y, z, stop, ms) {
  await bot.lookAt(new Vec3(x, y, z), true);
  bot.setControlState('forward', true);
  const started = Date.now();
  while (Date.now() - started < ms && !stop(bot.entity.position)) {
    await sleep(50);
  }
  bot.setControlState('forward', false);
  await sleep(300);
}

function blockName(x, y, z) {
  const block = bot.blockAt(new Vec3(x, y, z));
  return block ? block.name : null;
}

setTimeout(() => finish({ error: 'timed out' }), 300000);
process.on('uncaughtException', (error) => finish({ error: String(error && error.stack || error) }));
process.on('unhandledRejection', (error) => finish({ error: String(error && error.stack || error) }));

bot = mineflayer.createBot({ host, port: Number(port), username: 'RtMover', version, auth: 'offline', hideErrors: false });
light = track(bot._client, () => bot.game.minY);
bot.on('kicked', (reason) => finish({ error: 'kicked: ' + JSON.stringify(reason) }));
bot.on('error', (error) => finish({ error: String(error) }));
bot.once('spawn', async () => {
  if (!(await arrive(134.5, 15.5))) {
    finish({ error: 'never reached the room' });
    return;
  }
  await sleep(3000);
  const failures = [];
  const seen = {};

  // The sealed cave: fake and dark first, real and lit once the bot stands in it.
  seen.caveBefore = CAVE_AIR.map(([x, y, z]) => blockName(x, y, z) + '/' + light('block', x, y, z));
  for (const [x, y, z] of CAVE_AIR) {
    if ((light('block', x, y, z) || 0) !== 0) failures.push({ problem: 'the sealed cave is lit on the client before it was seen', x, y, z });
  }
  say(bot, 'tp @s 165.0 -40 4.0 0 0');
  if (!(await arrive(165.0, 4.0))) failures.push({ problem: 'never got to the tunnel' });
  await sleep(2000);
  await walk(165.0, -38.4, 30, (p) => p.z >= 13.6, 10000);
  await walk(180, -38.4, 14.0, (p) => p.x >= 172, 10000);
  await sleep(3000);
  seen.caveAfter = CAVE_AIR.map(([x, y, z]) => blockName(x, y, z) + '/' + light('block', x, y, z));
  for (const [x, y, z, expected] of CAVE_AIR) {
    const name = blockName(x, y, z);
    const has = light('block', x, y, z);
    if (name !== 'air') failures.push({ problem: 'the cave did not turn real here', x, y, z, block: name });
    else if (has !== expected) failures.push({ problem: 'the cave is real here but its light is ' + has + ', not ' + expected, x, y, z });
  }

  // The shaft, from above: hovering in it, so nothing stands between the eye and the bottom.
  say(bot, 'gamemode creative');
  say(bot, 'tp @s 199.5 21 7.5 0 90');
  if (!(await arrive(199.5, 7.5))) {
    finish({ error: 'never got over the shaft', failures, seen });
    return;
  }
  bot.creative.startFlying();
  await bot.look(0, -Math.PI / 2, true);
  await sleep(10000);
  seen.shaft = [];
  for (const [x, z] of SHAFT_COLUMNS) {
    for (const y of SHAFT_DEPTHS) {
      const name = blockName(x, y, z);
      const sky = light('sky', x, y, z);
      seen.shaft.push(name + '/' + sky);
      if (name !== 'air') failures.push({ problem: 'the shaft did not turn real here', x, y, z, block: name });
      else if (sky !== 15) failures.push({ problem: 'the shaft is real here but its sky light is ' + sky, x, y, z });
    }
  }
  if (light.error) failures.push({ problem: 'a light packet could not be read', error: light.error });
  say(bot, 'gamemode survival');
  finish({ failures, seen });
});
