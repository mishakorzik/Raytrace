# Raytrace (Fabric)

The same packet-level anti-ESP / anti-Xray protection as the Paper plugin, as a Fabric server mod. **One jar runs on every
Minecraft version from 1.18 to 26.x**.

Everything the plugin does is here, unchanged: fake terrain below the real surface with per-player earned cells, the look-direction
pass, idle refinement and the frontier, the open-air fill, entity hiding without spawn-then-remove (bundles included), hidden
block changes, block entities, sounds, particles, explosions and the locator bar, `/raytrace reload` and `/raytrace why`, the API
and every start-up self-check.

## Install

- Fabric Loader 0.14 or newer, and **Fabric API** for your Minecraft version (any build: the mod depends on its modules, which
  every Fabric API since 1.18 has).
- Java: whatever the server itself needs (17 for 1.18 – 1.20.4, 21 for 1.20.5 – 1.21.11, 25 for 26.x).
- Put `Raytrace-Fabric-<version>.jar` into `mods/`. It is a server-side mod: players need nothing.

On start the console shows a few lines with the version and what is protected, and a few seconds later the self-check summary:

```
Raytrace 1.0.5 enabled on Minecraft 1.21.11 (intermediary names, built 2026-12-09 14:37)
  Worlds: overworld, the_nether, the_end
  Cell size: blocks 8, entities 4
  Permissions: operator level 2 (install a permissions mod such as LuckPerms to use raytrace.admin / raytrace.bypass)
Raytrace self-checks passed (156).
```

Any failed check is printed as a warning of its own with what it means for the protection.

## Configuration

`config/raytrace/config.yml`, written on first start. It is the plugin's `config.yml` with the same options and ranges; only the
world names differ: worlds are listed by dimension id (`"minecraft:overworld"`, `"minecraft:the_nether"`, `"minecraft:the_end"`,
or a modded dimension's id). The Paper names `world`, `world_nether` and `world_the_end` are accepted too, so a configuration copied
from the plugin works as it is. Fake blocks may be written `STONE`, `stone` or `minecraft:stone`; modded blocks by their id.

## Commands and permissions

| Command | Permission | Purpose |
| --- | --- | --- |
| `/raytrace reload` | `raytrace.admin` | Reload `config.yml`, clear caches and re-mask every player. |
| `/raytrace why <player> <x> <y> <z>` | `raytrace.admin` | Why the block is real or fake for that player (see the main README). |

`/rt` is an alias. Permissions go through **fabric-permissions-api** when a permissions mod provides it (LuckPerms does). Without
one, `raytrace.admin` falls back to operator level 2 and `raytrace.bypass` is granted to nobody. Spectators are always exempt.
From 26.4 the command's permission check goes through Fabric API's own permission API; with a Fabric API too old for that (as on
early 26.4 snapshots), `/raytrace` needs operator level 2.

## API for other mods

`com.heonezen.raytrace.api.RaytraceAPI.get()` – the same calls as the plugin's API. Players, entities and levels are the game's own
objects (`ServerPlayer`, `Entity`, `ServerLevel`), passed as `Object`, so the API is the same on every game version.

## How one jar fits every version

The mod is compiled against no Minecraft version at all. It reaches the game by its Mojang names, exactly as the plugin does on
Paper:

- Minecraft 26.1 and newer is not obfuscated: the names are used as they are.
- 1.18 – 1.21.11 run under Fabric's intermediary names on a server. `src/main/resources/raytrace/names.gz` translates the names the
  mod uses for each of these 27 versions; it is built by `tools/MappingTable.java` from Mojang's server mappings and Fabric's
  intermediary. These versions are final, so the table never changes.
- Fabric API events are found by name and listened to through a runtime proxy, so no class of the mod names a game type.
- 26.4 builds its command tree only from its own argument, suggestion and permission types; where the game has them, `/raytrace`
  is made of those.

Where the game differs from Paper the mod uses the vanilla way: loaded chunks are read from the chunk map's published snapshot
(safe on the network threads), blocks straight from chunk sections, section block-update packets are built field by field, entities
are re-introduced through the server's own entity tracker, and teleports are seen from the connection's teleport counter.

## Build and test

```
./gradlew build  # the mod: build/libs/Raytrace-Fabric-<version>.jar, plus the unit tests
python tools/servertest.py <workDir> build/libs/Raytrace-Fabric-<version>.jar 1.18 1.20.1 1.21.11 26.3 --parallel 4 [--e2e] [--walk]
```

`servertest.py` sets up real Fabric servers (Fabric API from Modrinth), starts each with the right Java and reports Raytrace's
self-checks. `RAYTRACE_SERVER_JARS=<dir>` (holding `<version>/server.jar`) saves the launcher downloading the game again. With
`--e2e` it also builds a test cave and connects a real client (mineflayer; `npm install mineflayer` in the folder given by
`RAYTRACE_BOT_DIR`) that checks what reaches it:

- the ore in plain view is real; the ore inside the wall, the chest under the floor and the deep rock come as fake deepslate;
- the pig in the sealed pocket is never sent, the pig in the room is;
- a tunnel opened into the pocket shows as air and the pig comes through the server's entity tracker; closed again, the pig goes;
- `/raytrace why` answers for both cells and `/raytrace reload` re-masks the player.

`--walk` (it can be combined with `--e2e`) connects a second client to a pen of pigs that walk about while a wall is raised between
them and lowered again, for long and short spells in turn: each time the wall is lowered every pig must be back, each where the
server has it.

Tested this way on every Minecraft version from 1.18 to 26.3 (32 versions; the client checks, `--e2e` and `--walk`, on the 25
that mineflayer speaks), and on 26.4-snapshot-10, 26.4-rc-1 and 26.4-rc-2.
