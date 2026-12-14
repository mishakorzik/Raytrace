// End-to-end check of Raytrace with a real Minecraft client (mineflayer). servertest.py --e2e builds the test cave with console
// commands, starts this bot and teleports it into the cave; the bot then reports what its client actually received.
//
//   node bot.js <host> <port> <version>
//
// The cave (all of it inside a box of stone from y -45 to -15, x and z 0 to 31):
//   room       air x 9..14, y -27..-23, z 9..14; the bot stands at 11.5 -27 11.5, a pig stands at 11.5 -27 13.5
//   visible    diamond ore at 15 -25 12, in the room's east wall (plain view)
//   hidden     diamond ore at 17 -25 12, two blocks inside that wall; a chest at 11 -34 11, six blocks under the floor
//   pocket     air x 18..20, y -26..-24, z 10..12, sealed in stone, with a pig in it and glowstone in its corner (20 -24 10)
// Expected: the visible ore is real; the hidden ore, the chest and the deep stone come as fake deepslate; the hidden pig is never
// sent, the pig in the room is; the pocket's light comes as 0 (the glowstone's light would show the pocket through the stone).
//
// Then the console opens a tunnel from the room into the pocket (after PHASE1): the pocket pig must come to the client through the
// server's entity tracker, and the tunnel must show as air. The console closes the tunnel again (after PHASE2): the pig must be
// taken away. RESULT carries every finding.
const mineflayer = require('mineflayer');
const { Vec3 } = require('vec3');
// The light as the server sent it: mineflayer's own reading does not follow the game's layout for light updates.
const { track } = require('./rawlight');

const [host, port, version] = process.argv.slice(2);
const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
const bot = mineflayer.createBot({ host, port: Number(port), username: 'RtBot', version, auth: 'offline', hideErrors: false });
const light = track(bot._client, () => bot.game.minY);
let finished = false;

function finish(result) {
  if (finished) return;
  finished = true;
  console.log('RESULT ' + JSON.stringify(result));
  // Stays a few seconds, so the console commands that follow (/raytrace reload) still find the player online.
  setTimeout(() => {
    try { bot.quit(); } catch (e) { /* already gone */ }
    setTimeout(() => process.exit(0), 1000);
  }, result.error ? 0 : 5000);
}

function blockName(x, y, z) {
  const block = bot.blockAt(new Vec3(x, y, z));
  return block ? block.name : null;
}

function pocketPigSeen() {
  return Object.values(bot.entities).some((e) => e.name === 'pig' && e.position.x >= 17.5 && e.position.x <= 21 && e.position.z >= 9.5 && e.position.z <= 13);
}

bot.on('kicked', (reason) => finish({ error: 'kicked: ' + JSON.stringify(reason) }));
bot.on('error', (error) => finish({ error: String(error) }));
setTimeout(() => finish({ error: 'timed out' }), 150000);

bot.once('spawn', async () => {
  console.log('BOT SPAWNED');
  const started = Date.now();
  while (Date.now() - started < 60000) {
    const p = bot.entity.position;
    if (Math.abs(p.x - 11.5) < 1 && Math.abs(p.y + 27) < 1.5 && Math.abs(p.z - 11.5) < 1) break;
    await sleep(250);
  }
  const p = bot.entity.position;
  if (!(Math.abs(p.x - 11.5) < 1 && Math.abs(p.y + 27) < 1.5)) {
    finish({ error: 'never reached the cave, at ' + p });
    return;
  }
  console.log('BOT IN CAVE');
  // Look around the room: east wall first (the visible ore), then the rest.
  const looks = [[-Math.PI / 2, 0], [0, 0], [Math.PI / 2, 0], [Math.PI, 0], [-Math.PI / 2, -0.3]];
  for (const [yaw, pitch] of looks) {
    await bot.look(yaw, pitch, true);
    await sleep(800);
  }
  await sleep(6000);
  const pigs = Object.values(bot.entities).filter((e) => e.name === 'pig');
  const result = {
    visibleOre: blockName(15, -25, 12),
    hiddenOre: blockName(17, -25, 12),
    hiddenChest: blockName(11, -34, 11),
    deepStone: blockName(28, -40, 28),
    roomWall: blockName(15, -25, 10),
    roomFloor: blockName(11, -28, 11),
    roomPig: pigs.some((e) => Math.abs(e.position.x - 11.5) < 1.5 && Math.abs(e.position.z - 13.5) < 1.5),
    pocketPig: pocketPigSeen(),
    // The light the client was sent for the sealed pocket: 0 when the light of fake blocks is cleared, 12 next to the glowstone if not.
    pocketLight: light('block', 19, -25, 11) || 0,
  };
  console.log('PHASE1 ' + JSON.stringify(result));
  // The console opens the tunnel now; look through it at the pocket.
  await sleep(1500);
  await bot.lookAt(new Vec3(19.5, -25.4, 11.5), true);
  let opened = false;
  for (let i = 0; i < 40 && !opened; i++) {
    await sleep(250);
    opened = pocketPigSeen();
  }
  result.tunnelPig = opened;
  result.tunnelBlock = blockName(17, -25, 11);
  console.log('PHASE2 ' + JSON.stringify({ tunnelPig: opened }));
  // The console closes the tunnel now: the pig must be taken away within a second or so.
  await sleep(1000);
  let gone = false;
  for (let i = 0; i < 40 && !gone; i++) {
    await sleep(250);
    gone = !pocketPigSeen();
  }
  result.closedPig = !gone;
  finish(result);
});
