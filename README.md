# Raytrace (NeoForge)

Raytrace is a self-contained packet-level anti-ESP and anti-Xray mod for **NeoForge servers, Minecraft 1.20.2+**. One jar
for every version. It does not add blocks, commands for players, or dependencies; it rewrites the packets already sent to each
client.

## What it does

- **Terrain masking.** Blocks below the real surface are replaced in chunk packets with configured fake blocks (stone, deepslate,
  netherrack, end stone). A player earns cells by looking at them: a small ray pattern traces what they can legitimately see and
  sends the real blocks back for those cells only. The natural surface layer stays real, so beaches, oceans, ice, trees, cave
  entrances and what stands in a cage of bars (the End's crystals) do not turn into a flat stone world. Ores, chests, spawners and other valuable blocks inside that visual surface buffer
  are still masked until earned.
- **Entity hiding.** Mobs, players, minecarts (including chest, hopper, furnace and TNT minecarts), boats, item frames, paintings,
  armor stands and dropped items are hidden when every sampled ray from the eye to their silhouette is blocked by a wall or by
  terrain the viewer still sees as fake. The centre ray is checked first, so a plainly visible entity costs one ray instead of the
  full sample grid. Each kind has its own switch (`hide-mobs`, `hide-players`, `hide-vehicles`, `hide-decorations`, `hide-items`).
- **No spawn-then-remove.** The server introduces an entity to a client as one bundle (spawn, metadata, equipment, attributes).
  Raytrace looks inside the bundle, so an entity that is hidden at that moment is never announced to the client at all: no spawn
  packet, and no remove packet later. When it becomes visible the server's own tracker introduces it with its current state.
- **Effects and sounds.** Particles, block animations and distant sounds whose origin is hidden are dropped. Important sounds
  (explosions, ender dragon, wither, end crystal, portals) are always allowed, and explosions keep their knockback. Hidden chests
  and other block entities have their block-entity data suppressed as well.
- **Light.** The light of every block the viewer sees as fake is zeroed in the chunk packet and in light updates, so a lit cave or
  a lava lake behind fake stone does not show up as a bright spot. Terrain that turns real gets its real light with it. The packets
  are built per player, so nobody else's light changes.
- **Cross-version packet access.** Server internals are accessed reflectively. A missing lookup disables only that feature instead
  of breaking the connection or the protection.

## Supported versions

| Requirement | Version |
| --- | --- |
| Minecraft | 1.20.2+ |
| NeoForge | 20.2+ |
| Java | what the server itself needs (17 for 1.20.2 - 1.20.4, 21 for 1.20.5 - 1.21.11, 25 for 26.x) |

NeoForge has no stable release for 1.21.2, 1.21.6, 1.21.7 and 1.21.9 - only betas - and those work too.

### Why 1.20.1 uses the Forge jar

NeoForge 47 (Minecraft 1.20.1) is the fork before the packages were renamed: it still runs on `net.minecraftforge.*` and on SRG
member names (`m_19879_` instead of `getId`). This jar carries the `net.neoforged` entry point, which that line does not look for.
The Forge jar does - it has the `net.minecraftforge` entry point and the SRG name table - so on NeoForge 1.20.1 use
`Raytrace-Forge-<version>.jar`. From 20.2 on NeoForge runs on Mojang's names and this jar is the one to use.

## Install

- NeoForge for your Minecraft version, server side. Nothing is needed on the client.
- Put `Raytrace-NeoForge-<version>.jar` into `mods/`.

On start the console shows a few lines with the version and what is protected, and a few seconds later the self-check summary:

```
Raytrace 1.0.6 enabled on NeoForge for Minecraft 26.3 (Mojang names, built 2026-12-10 20:50)
  Worlds: overworld, the_nether, the_end
  Cell size: blocks 8, entities 4
  Permissions: operator level 2 (LuckPerms or another permissions mod adds raytrace.admin / raytrace.bypass)
Raytrace self-checks passed (158).
```

Any failed check is printed as a warning of its own with what it means for the protection.

## Configuration

`config/raytrace/config.yml`, written on first start. It is the plugin's `config.yml` with the same options and ranges; only the
world names differ: worlds are listed by dimension id (`"minecraft:overworld"`, `"minecraft:the_nether"`, `"minecraft:the_end"`,
or a modded dimension's id). The Paper names `world`, `world_nether` and `world_the_end` are accepted too, so a configuration
copied from the plugin works as it is. Fake blocks may be written `STONE`, `stone` or `minecraft:stone`; modded blocks by their id.

- `worlds.<world>.surface-buffer` is the number of blocks of **natural soil** above the cutoff that stay real. It is not a
  radius. `8` is a good visual default; smaller values hide more, larger values show more natural surface. Ores and containers
  inside the buffer remain hidden until their cell is earned. Negative disables surface awareness.
- `grids.blocks.size` is the terrain cell size. `10` is cheap and coarse; `2` is precise and much more update-heavy. A cell becomes
  fully real when earned, so a coarse grid also reveals a larger area around the player. Use `2` when precise hiding of very shallow
  ores matters.
- `grids.blocks.scan-ticks` is the minimum delay between full terrain scans. `1` means every tick. All timing in this config is in
  ticks, not milliseconds. Old `refresh-interval-millis` values are converted automatically (50 ms = 1 tick).
- `grids.entities.size` is the entity silhouette sample grid: `5` means up to 5x5 = 25 thin rays. The centre ray short-circuits
  visible entities. Smaller is faster but has coarser edges.
- `grids.entities.scan-ticks` is how often hidden living entities are rechecked.
- `grids.entities.scan-radius-blocks` should be at least the server's entity tracking range.
- `grids.entities.occlusion-blocks` is the number of solid blocks an entity ray may pass through. `1` hides behind one wall; higher
  values keep partially covered entities visible.
- `hide-effects` and `far-sound-distance` control particles, animations and minor sounds.

## Commands and permissions

| Command | Permission | Purpose |
| --- | --- | --- |
| `/raytrace reload` | `raytrace.admin` | Reload `config.yml`, clear caches and rescan players. |
| `/raytrace why <player> <x> <y> <z>` | `raytrace.admin` | Show why the block at `x y z` is real or fake for that player. |

- `/rt` is a short alias for `/raytrace`.
- `raytrace.bypass` is **not granted to operators by default**. Players with it bypass masking.
- Spectators are exempt automatically.
- `hide-effects: true` controls particles, animations and minor sounds.
- Block updates are always kept consistent with the terrain mask, regardless of `hide-effects`.

### Diagnosing a block

`/raytrace why` helps when a player reports a fake block in plain sight (a ghost block) or a real block that should be hidden. It
works from the console as well. The player must be online and the block within 512 blocks of their eye on every axis. The answer is
one line, for example:

```
cell 15,-2,-43 real=false hiddenTerrain=true allAir=false dist=23.4 centreSeen=false fillQueue=false retryDue=false neighbours[fm- fm- fm- Ra- fm- fm- ] chunkLoaded=true packetMask=58/66 revealTop=66
```

- `cell` - the terrain cell holding the block (block coordinates divided by `grids.blocks.size`).
- `real` - the player has earned the cell and gets its real blocks.
- `hiddenTerrain` - the cell overlaps masked terrain of a loaded chunk. `false` means nothing in it is faked, so `real` does not
  matter.
- `allAir` - every block of the cell is air.
- `dist` - distance from the player's eye to the cell centre, in blocks.
- `centreSeen` - the eye sees the cell centre through at most `grids.blocks.occlusion-grace-blocks` solid blocks.
- `fillQueue` / `retryDue` - the open-air fill has cells queued for the player / remembered cells are due for another try.
- `neighbours[...]` - the six face neighbours in the order -X, +X, -Y, +Y, -Z, +Z, three letters each: `R` real or `f` fake for
  the player, `a` all air or `m` not, `+` if the open-air fill can reveal this cell from that neighbour right now, `-` if not.
- `chunkLoaded` - the chunk holding the block is loaded.
- `packetMask` - the cutoffs chunk packets use in this column, as `soil/hard`: everything below `soil` is sent fake, between `soil`
  and `hard` only ores, containers and other valuables are. `-` when the chunk has no cached cutoffs.
- `revealTop` - the column's current hard cutoff: an earned cell sends real blocks at least up to it.

## API for other mods

`com.heonezen.raytrace.api.RaytraceAPI` is the whole surface. It is a singleton: `RaytraceAPI.get()` returns null until Raytrace is
running, `isAvailable()` says whether it is there.

```java
RaytraceAPI api = RaytraceAPI.get();
if (api != null && api.isWorldProtected(level)) {
    boolean hidden = api.isBlockHidden(player, x, y, z);  // is this block fake for this viewer right now?
    boolean unseen = api.isEntityHidden(player, entity);  // is this entity withheld from this viewer?
    api.forceRevealBlock(player, x, y, z);                // any thread: runs on the server thread
}
```

| Method | Meaning |
| --- | --- |
| `isAvailable()`, `get()` | whether Raytrace is running, and the instance |
| `isBypassed(player)` | spectator, or `raytrace.bypass` (re-read every 2 s) |
| `isBlockVisible` / `isBlockHidden` | whether that block is real or fake for this viewer |
| `isEntityVisible` / `isEntityHidden` | whether Raytrace withholds that entity from this viewer |
| `isWorldProtected(level)` | whether the protection is on in that level |
| `forceRevealBlock(player, x, y, z)` | reveal that cell to this viewer (at once on that player's thread, handed to it from any other) |
| `resetPlayer(player)` | re-evaluate everything for this viewer, as on a teleport (on that player's thread, like `forceRevealBlock`) |

Every method may be called from any thread: the reads answer at once, and the two writes run on the player's thread.

Game objects are passed as `Object`, because the mod compiles against no Minecraft version - pass a `ServerPlayer`, an `Entity`
or a `ServerLevel`. A wrong object is rejected with an `IllegalArgumentException` naming the type it got.

To compile against it, put the mod jar on your compile classpath as `compileOnly`; at runtime both mods share one class loader, so
nothing has to be bundled. Declare a dependency on `raytrace` in your `neoforge.mods.toml` so it loads first.

## How the mask is built

For every loaded chunk, Raytrace resolves a per-column ceiling from the configured layer bands and the live height map. Everything
below that ceiling is encoded as the fake block for that Y band. `surface-buffer` keeps the top few blocks of natural soil real for
a smooth coastline and tree line. A second, un-buffered cutoff is used for ores, chests, spawners and block entities, so with a fine
grid (for example `grids.blocks.size: 2`) a shallow ore four blocks below the surface is still hidden even when the surrounding
dirt is real. Lower the buffer if you want an even stricter surface.

When a player looks at a cell, the ray walk records the grid cells it passes through. Cells within the occlusion allowance are
marked visible for that player. The real block data for those cells is sent with a normal multi-block change, so the client keeps
correct collision and does not see fake blocks where it has line of sight.

## How one jar covers every version

The build compiles against no Minecraft version at all. Every game class is reached by name at runtime, through method handles
resolved once and kept in static final fields, so the JIT inlines them like direct calls. The only NeoForge type named at compile
time is `@Mod`, and it comes from a stub source set that is never put in the jar: the class file records the annotation's name, and
the loader resolves it against its own copy.

That is also why the jar is Java 17 bytecode: it has to load on 1.20.2, which runs on Java 17, and it uses nothing newer.

The loader layer is one file, `platform/LoaderEvents`: `NeoForge.EVENT_BUS`, `EventPriority` and the
`addListener(EventPriority, boolean, Class, Consumer)` overload, which is the only one that names the event class itself (a lambda
cannot carry its generic type). Everything else in `platform/` only ever touches vanilla classes, so it is the code the Fabric
build uses as well.

### Version differences the layer absorbs

| What | 20.2 - 20.4 | 20.6 - 26.3 |
| --- | --- | --- |
| Server tick | `TickEvent.ServerTickEvent` with a `phase` field | `ServerTickEvent.Pre` / `.Post` |
| Block break | `BlockEvent.BreakEvent` | `BlockEvent.BreakEvent` up to 21.11, `level.block.BreakBlockEvent` from 26.1 |
| Mod metadata | `META-INF/mods.toml` | `META-INF/neoforge.mods.toml` (both are shipped) |

## Performance

- Reflection results (including "no such field") are cached; a missing lookup costs one exception per server start, not one per
  packet.
- Rays read block data straight from the server chunk, with no block object per step.
- Scans have a time budget per player (`max-scan-micros`) and a shared one for all players per tick and server thread
  (`max-scan-micros-per-tick`), for terrain and for entities alike; a scan that runs out resumes where it stopped. After a few
  refinement passes nothing runs while the player stands still.
- Entity verdicts are reused while nothing moved and no block next to their sight line changed; the entity list is filtered while it is collected; entity data is read through
  method handles.
- Revealed terrain is built from server block states, and blocks that already match the fake block are not sent. Cells are pruned
  per chunk column instead of by scanning every earned cell.
- Unchanged chunk sections are copied byte for byte instead of re-encoded.
- The permission lookup runs every 2 seconds instead of every tick.
- **Bandwidth:** masks are single-value palettes, so fully masked chunk sections usually encode smaller than real terrain. Chunks
  are still sent; Raytrace does not skip them. Hidden entities also drop their spawn, movement, equipment and metadata packets.
  Expect a useful reduction in busy areas, not a fixed percentage, because the saving depends on terrain and entity mix.
- **Server load:** the protection adds ray scans and chunk rewriting. Terrain scans are budgeted and throttled by `scan-ticks`;
  entity checks are throttled separately. On a very busy server, raise `grids.blocks.scan-ticks`, lower the entity check frequency
  (higher `grids.entities.scan-ticks`), or use a slightly smaller entity grid. The defaults are tuned to be conservative.

## Build and test

```
./gradlew build  # the mod: build/libs/Raytrace-NeoForge-<version>.jar, plus the unit tests
python tools/servertest.py <workDir> build/libs/Raytrace-NeoForge-<version>.jar 20.2.93 21.1.268 26.3.0.119 --parallel 2
python tools/e2e/mobs.py [--join | --light | --view | --end] <serverDir> <minecraftVersion> <port> <java> -Xmx2G @user_jvm_args.txt @libraries/net/neoforged/neoforge/<version>/win_args.txt
```

`servertest.py` runs the NeoForge installer for each version, starts the server with the Java that Minecraft version needs and
reports Raytrace's self-checks: the summary plus every warning or error the mod logged. A version is a NeoForge one,
`26.3.0.119`, not a Minecraft one.

`tools/e2e/mobs.py` puts a real client (mineflayer) on a server `servertest.py --keep` left: mobs hidden behind walls that
come and go, moved while hidden, rejoins, respawns and a sealed cave are compared with what the server has, `--join` checks that a
player joining into loaded chunks gets neither the real terrain nor a hidden mob, `--light` that a lit cave and a dug-out
shaft get their real light once they turn real, `--view` that every block in view of a dug-out chunk of natural terrain is real
(a spectator bot, exempt from the mask, gives the truth), and `--end` that the End's caged crystals are shown as they are. The server must use port `<port>`.

`JAVA17`, `JAVA21` and `JAVA25` point at the three JDKs if they are not on `PATH`. `--keep` leaves the server directories in place
for a look at the logs, `--timeout` caps how long a server may take to stop, and `--parallel N` runs N servers at once.
