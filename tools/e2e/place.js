// The mobs of the test place mobs.py builds. The bot removes and summons them itself, as an operator, as do all commands that pick
// entities: the Folia console cannot select entities.
const CLEAR = 'kill @e[type=!player,x=128,y=-50,z=0,dx=63,dy=35,dz=31]';
const SUMMON = [
  'summon pig 148.5 -30 12.5 {NoAI:1b,PersistenceRequired:1b,Silent:1b,Tags:["rtA"]}',
  'summon armor_stand 150.5 -30 18.5 {Tags:["rtB"]}',
  'summon cow 153.5 -30 8.5 {PersistenceRequired:1b,Silent:1b,Tags:["rtC"]}',
  'summon cow 131.5 -30 5.5 {PersistenceRequired:1b,Silent:1b,Tags:["rtE"]}',
  'summon pig 175.5 -40 13.5 {NoAI:1b,PersistenceRequired:1b,Silent:1b,Tags:["rtP"]}',
  'summon sheep 177.5 -40 11.5 {NoAI:1b,PersistenceRequired:1b,Silent:1b,Tags:["rtS"]}',
  'summon cow 172.5 -40 16.5 {PersistenceRequired:1b,Silent:1b,Tags:["rtK"]}',
];

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

// Runs a command as the bot.
function say(bot, command) {
  bot.chat('/' + command);
}

// Removes whatever an earlier run left and summons the mobs afresh.
async function populate(bot) {
  say(bot, CLEAR);
  await sleep(1500);
  for (const command of SUMMON) say(bot, command);
  await sleep(1500);
}

module.exports = { say, populate, sleep };
