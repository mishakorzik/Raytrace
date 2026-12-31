package com.heonezen.raytrace;

import com.heonezen.raytrace.api.RaytraceAPI;
import com.heonezen.raytrace.command.RaytraceCommand;
import com.heonezen.raytrace.config.RaytraceConfig;
import com.heonezen.raytrace.config.WorldSettings;
import com.heonezen.raytrace.config.YamlSection;
import com.heonezen.raytrace.diagnostics.ChunkMaskSelfTest;
import com.heonezen.raytrace.diagnostics.NativePacketSelfTest;
import com.heonezen.raytrace.diagnostics.RayMathSelfTest;
import com.heonezen.raytrace.engine.FrontierSelfCheck;
import com.heonezen.raytrace.engine.VisibilitySelfCheck;
import com.heonezen.raytrace.engine.RaytraceEngine;
import com.heonezen.raytrace.engine.SurfaceHeights;
import com.heonezen.raytrace.platform.BlockStates;
import com.heonezen.raytrace.platform.ChunkPackets;
import com.heonezen.raytrace.platform.EntityTypes;
import com.heonezen.raytrace.platform.Game;
import com.heonezen.raytrace.platform.GameWorld;
import com.heonezen.raytrace.platform.LoaderEvents;
import com.heonezen.raytrace.platform.Log;
import com.heonezen.raytrace.platform.Messages;
import com.heonezen.raytrace.platform.Permissions;
import com.heonezen.raytrace.platform.Placements;
import com.heonezen.raytrace.platform.Tasks;
import com.heonezen.raytrace.platform.Tracker;
import com.heonezen.raytrace.protocol.NativeProtocol;
import com.heonezen.raytrace.util.Mappings;
import com.heonezen.raytrace.util.NmsBlockReader;
import com.heonezen.raytrace.util.UpdateCheck;
import com.mojang.brigadier.CommandDispatcher;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

// Packet-level anti-ESP and anti-Xray protection for Forge servers, Minecraft 1.18.2 - 26.3. This class holds the logic; the
// loader-specific subclass (ForgeEntry) carries the @Mod annotation.
public class RaytraceEntryPoint {

    // Every event is looked up by a list of names, so a version that renames one only needs another entry here.
    private static final String[] SERVER_STARTED = {
            "net.minecraftforge.event.server.ServerStartedEvent"
    };
    private static final String[] SERVER_STOPPING = {
            "net.minecraftforge.event.server.ServerStoppingEvent"
    };
    // Split into Pre and Post in 20.6; 20.2 and 20.4 carry the phase on the single event instead.
    private static final String[] TICK_PRE = {
            "net.minecraftforge.event.TickEvent$ServerTickEvent$Pre"
    };
    private static final String[] TICK = {
            "net.minecraftforge.event.TickEvent$ServerTickEvent"
    };
    private static final String[] ADDED_TO_LEVEL = {
            "net.minecraftforge.event.entity.EntityJoinLevelEvent",
            // 1.18 called the level a world.
            "net.minecraftforge.event.entity.EntityJoinWorldEvent"
    };
    private static final String[] LOGIN = {
            "net.minecraftforge.event.entity.player.PlayerEvent$PlayerLoggedInEvent"
    };
    private static final String[] LOGOUT = {
            "net.minecraftforge.event.entity.player.PlayerEvent$PlayerLoggedOutEvent"
    };
    private static final String[] RESPAWN = {
            "net.minecraftforge.event.entity.player.PlayerEvent$PlayerRespawnEvent"
    };
    private static final String[] DIMENSION = {
            "net.minecraftforge.event.entity.player.PlayerEvent$PlayerChangedDimensionEvent"
    };
    private static final String[] CHUNK_UNLOAD = {
            "net.minecraftforge.event.level.ChunkEvent$Unload",
            // 1.18 called the package "world".
            "net.minecraftforge.event.world.ChunkEvent$Unload"
    };
    private static final String[] BREAK = {
            "net.minecraftforge.event.level.BlockEvent$BreakEvent",
            // 1.18 called the package "world".
            "net.minecraftforge.event.world.BlockEvent$BreakEvent"
    };
    private static final String[] RIGHT_CLICK = {
            "net.minecraftforge.event.entity.player.PlayerInteractEvent$RightClickBlock"
    };
    private static final String[] COMMANDS = {
            "net.minecraftforge.event.RegisterCommandsEvent"
    };
    // Fired on the game bus while the permission API is built: the nodes have to be added there, or every check throws.
    private static final String[] PERMISSION_NODES = {
            "net.minecraftforge.server.permission.events.PermissionGatherEvent$Nodes"
    };

    private volatile RaytraceConfig config;
    private volatile RaytraceEngine engine;
    // Events that could not be registered: each is a self-check failure.
    private final List<String> eventProblems = new ArrayList<>();
    // Made once: a lambda written at the call site would be a new object on every tick.
    private final Placements.Reveal reveal = this::revealIfMasked;

    public RaytraceEntryPoint() {
        // Only events are registered here: the game's registries are not complete yet. Everything else starts with the server.
        event(LoaderEvents.listen(SERVER_STARTED, event -> onServerStarted(NativeProtocol.invokeIfPresent(event, "getServer"))), "server start", true);
        event(LoaderEvents.listen(SERVER_STOPPING, event -> onServerStopping()), "server stop", true);
        String tick = LoaderEvents.listen(TICK_PRE, event -> onTickStart());
        if (tick != null) {
            tick = LoaderEvents.listen(TICK, event -> {
                if (LoaderEvents.isTickStart(event)) {
                    onTickStart();
                }
            });
        }
        event(tick, "server tick", true);
        event(LoaderEvents.listen(ADDED_TO_LEVEL, event -> {
            RaytraceEngine current = engine;
            if (current == null) {
                return;
            }
            Object entity = NativeProtocol.invokeIfPresent(event, "getEntity");
            if (Game.isServerPlayer(entity)) {
                // Up to 1.20.1 a joining player is sent the chunks already loaded around it, and the entities in them, while it is
                // added to its level - before the login event. The packet handler has to be in place by then.
                current.onConnectionInit(Game.listener(entity));
            }
        }), "player added to a level (up to 1.20.1 a joining player gets the chunks already loaded around it and their entities unfiltered)", false);
        event(LoaderEvents.listen(LOGIN, event -> {
            RaytraceEngine current = engine;
            Object player = NativeProtocol.invokeIfPresent(event, "getEntity");
            if (current != null && Game.isServerPlayer(player)) {
                // The packet handler went in when the player was added to its level; this finishes the set-up.
                current.onJoin(player);
            }
        }), "player join", true);
        event(LoaderEvents.listen(LOGOUT, event -> {
            RaytraceEngine current = engine;
            if (current != null) {
                current.onQuit(Game.uuid(NativeProtocol.invokeIfPresent(event, "getEntity")));
            }
        }), "player quit", false);
        event(LoaderEvents.listen(CHUNK_UNLOAD, event -> {
            RaytraceEngine current = engine;
            GameWorld world = GameWorld.of(NativeProtocol.invokeIfPresent(event, "getLevel"));
            Object position = NativeProtocol.invokeIfPresent(NativeProtocol.invokeIfPresent(event, "getChunk"), "getPos");
            if (current != null && world != null && position != null) {
                Number x = NativeProtocol.readNumber(position, "x", "getX");
                Number z = NativeProtocol.readNumber(position, "z", "getZ");
                if (x != null && z != null) {
                    current.onChunkUnload(world, x.intValue(), z.intValue());
                }
            }
        }), "chunk unload (earned cells of unloaded chunks are kept until the player moves away)", false);
        event(LoaderEvents.listen(BREAK, event -> {
            Object player = NativeProtocol.invokeIfPresent(event, "getPlayer");
            int[] position = Placements.blockPos(NativeProtocol.invokeIfPresent(event, "getPos"));
            if (Game.isServerPlayer(player) && position != null) {
                revealIfMasked(player, position[0], position[1], position[2]);
            }
        }), "block break (a mined block next to hidden terrain shows a moment later)", false);
        event(LoaderEvents.listen(RIGHT_CLICK, event -> {
            if (engine != null) {
                Object player = NativeProtocol.invokeIfPresent(event, "getEntity");
                if (Game.isServerPlayer(player)) {
                    Placements.remember(player, NativeProtocol.invokeIfPresent(event, "getHitVec"));
                }
            }
        }), "block placement (a block placed into hidden terrain shows a moment later)", false);
        event(LoaderEvents.listen(RESPAWN, event -> {
            RaytraceEngine current = engine;
            if (current != null) {
                current.resetPlayer(NativeProtocol.invokeIfPresent(event, "getEntity"), true);
            }
        }), "respawn", false);
        event(LoaderEvents.listen(DIMENSION, event -> {
            RaytraceEngine current = engine;
            if (current != null) {
                current.resetPlayer(NativeProtocol.invokeIfPresent(event, "getEntity"));
            }
        }), "world change", false);
        event(LoaderEvents.listen(PERMISSION_NODES, event -> {
            String problem = Permissions.registerNodes(event);
            if (problem != null) {
                Log.warning("Raytrace: " + problem + "; /raytrace falls back to operator level 2 and " + Permissions.BYPASS + " is off for everyone.");
            }
        }), "permission nodes", false);
        event(LoaderEvents.listen(COMMANDS, event -> {
            Object dispatcher = NativeProtocol.invokeIfPresent(event, "getDispatcher");
            if (dispatcher instanceof CommandDispatcher<?> commands) {
                @SuppressWarnings("unchecked")
                CommandDispatcher<Object> typed = (CommandDispatcher<Object>) commands;
                RaytraceCommand.register(typed, this::commandTarget);
            }
        }), "commands (/raytrace)", false);
    }

    private void event(String problem, String what, boolean essential) {
        if (problem == null) {
            return;
        }
        String line = what + ": " + problem;
        if (essential) {
            Log.severe("Raytrace cannot run without the Forge event for " + line + ". This Forge version is not supported.");
        }
        synchronized (eventProblems) {
            eventProblems.add(line);
        }
    }

    private RaytraceCommand.Target commandTarget() {
        RaytraceConfig currentConfig = config;
        RaytraceEngine currentEngine = engine;
        return currentConfig == null || currentEngine == null ? null : new RaytraceCommand.Target(currentConfig, currentEngine);
    }

    private void onServerStarted(Object server) {
        if (server == null) {
            Log.severe("Raytrace: the server start event carried no server; nothing is protected.");
            return;
        }
        Game.setServer(server);
        if (Game.srgNames()) {
            // 1.20.4 and older run on SRG member names (m_19879_ instead of getId), and the bundled name table could not translate them:
            // saying so is better than a page of failed lookups.
            String why = Mappings.problem();
            Log.severe("Raytrace: this Minecraft runs on SRG member names that the bundled name table does not cover" + (why == null ? "" : " (" + why + ")") + ". Nothing is protected.");
            return;
        }
        String mappingProblem = Mappings.problem();
        if (mappingProblem != null) {
            Log.warning("Raytrace: " + mappingProblem);
        }
        String blockProblem = BlockStates.init();
        RaytraceConfig loaded = new RaytraceConfig(configPath());
        int surveyed = EntityTypes.survey(Game.overworld());
        RaytraceEngine created = new RaytraceEngine(loaded);
        config = loaded;
        engine = created;
        RaytraceAPI.setInstance(new RaytraceAPI(created, loaded));
        created.start();
        // A few lines on every start, so the log always shows which build runs and what it protects.
        Log.info("Raytrace " + modVersion() + " enabled on " + LoaderEvents.loaderName() + " for Minecraft " + Mappings.gameVersion() + " (" + (Mappings.active() ? "translated names" : "Mojang names") + ", built " + buildStamp() + ")");
        Log.info("  Worlds: " + worldNames(loaded.protectedWorlds()));
        Log.info("  Cell size: blocks " + loaded.blockGrid().size() + ", entities " + loaded.entityGrid().size());
        Log.info("  Permissions: " + Permissions.describe());
        if (loaded.checkForUpdate()) {
            UpdateCheck.check(modVersion(), Log::info, Log::warning);
        }

        SelfCheckReport report = new SelfCheckReport(6);
        // What this server's internals allow: each problem is a warning of its own, each working part one passed check.
        report.check("server access", firstProblem(Game.serverProblem(), Game.playerProblem()), "nothing can be protected");
        report.check("loaded chunks", NmsBlockReader.problem(), "rays see no terrain, so nothing underground becomes real for players");
        report.check("block registry", blockProblem, "ores and containers are not recognised and every block counts as valuable");
        report.check("entity types", surveyed > 0 ? null : "no entity type could be classified", "entities are recognised only by their server class, spawns may show for a moment");
        report.check("chunk masking support", created.chunkMaskingProblem(), "the terrain is sent unmasked; mobs, players and effects are still hidden");
        report.check("chunk resend", ChunkPackets.problem(), "after /raytrace reload chunks keep their old mask until the players move");
        report.check("light resend", ChunkPackets.lightProblem(), "terrain that turns real keeps the dark light of its mask until the server sends light there again");
        report.check("block-change packets", created.blockUpdateSupportProblem(), "hidden block changes are dropped, and visible changes bundled with them may be missed until the next chunk update");
        report.check("positional effects", created.effectPositionSupportProblem(), "sounds, particles, explosions and block events may reveal hidden activity");
        report.check("entity spawn filter", NativeProtocol.entitySpawnSupportProblem(), "a hidden entity may be visible for a moment before the scan removes it");
        report.check("entity tracker", firstProblem(Tracker.problem(), Game.entityLookupProblem()), "hidden entities come back from their first spawn packet, where they were back then, instead of through the server's tracker");
        report.check("column surfaces", SurfaceHeights.surfaceProblem(), "the mask follows the configured below-y instead of the real ground");
        report.check("block shapes", NmsBlockReader.shapesAvailable() ? null : NmsBlockReader.shapeFailure(), "partial blocks (stairs, slabs) count as full blocks");
        report.check("packet bundles", created.bundleSupportProblem(), "spawns inside bundles may be visible for a moment");
        report.check("command replies", Messages.problem(), "/raytrace answers nothing");
        report.check("permissions", Permissions.problem(), "/raytrace is refused to everyone");
        // Entities farther than this are never checked; vanilla tracks players up to 128 blocks.
        report.check("entity radius", loaded.entityGrid().scanRadiusBlocks() < 128
                ? "grids.entities.scan-radius-blocks (" + (int) loaded.entityGrid().scanRadiusBlocks() + ") is below the vanilla tracking range (128)"
                : null, "entities farther away are never hidden");
        // A top band at or below a world's floor masks nothing there.
        String bandProblem = null;
        for (Object level : Game.levels()) {
            GameWorld levelWorld = GameWorld.of(level);
            if (levelWorld == null) {
                continue;
            }
            WorldSettings levelSettings = loaded.worldSettings(levelWorld);
            if (levelSettings.terrainMaskingEnabled() && levelSettings.maskCeilingY() <= levelWorld.getMinHeight()) {
                bandProblem = "the highest below-y (" + levelSettings.maskCeilingY() + ") is at or below the floor of " + levelWorld.getName() + " (" + levelWorld.getMinHeight() + ")";
                break;
            }
        }
        report.check("layer bands", bandProblem, "nothing is masked in that world");
        synchronized (eventProblems) {
            for (String problem : eventProblems) {
                report.check("Forge event", problem, "that part of the protection reacts only on the next scan");
            }
        }
        report.groupDone();
        runSelfTestLater(report);
    }

    // "minecraft:overworld, minecraft:the_nether" reads better in a log line as "overworld, the_nether".
    private static String worldNames(List<String> worlds) {
        if (worlds.isEmpty()) {
            return "none - nothing is protected";
        }
        StringBuilder line = new StringBuilder();
        for (String world : worlds) {
            if (line.length() > 0) {
                line.append(", ");
            }
            line.append(world.startsWith("minecraft:") ? world.substring("minecraft:".length()) : world);
        }
        return line.toString();
    }

    private static String firstProblem(String... problems) {
        for (String problem : problems) {
            if (problem != null) {
                return problem;
            }
        }
        return null;
    }

    private void onServerStopping() {
        RaytraceAPI.setInstance(null);
        RaytraceEngine current = engine;
        engine = null;
        if (current != null) {
            current.stop();
        }
        Tasks.clear();
        Placements.clear();
        GameWorld.clear();
        Game.setServer(null);
    }

    private void onTickStart() {
        Tasks.tick();
        RaytraceEngine current = engine;
        if (current == null) {
            return;
        }
        // Blocks placed by the packets handled since the last tick: shown to their placer before this tick sends the changes out.
        Placements.drain(reveal);
        current.tickAll();
    }

    // A player always sees the result of their own block edit, so that cell is revealed at once.
    private void revealIfMasked(Object player, int x, int y, int z) {
        RaytraceEngine current = engine;
        RaytraceConfig currentConfig = config;
        GameWorld world = GameWorld.of(Game.level(player));
        if (current == null || currentConfig == null || world == null) {
            return;
        }
        WorldSettings worldSettings = currentConfig.worldSettings(world);
        if (!worldSettings.isMaskedY(y, world.getMinHeight())) {
            return;
        }
        current.forceRevealBlock(player, x, y, z);
    }

    // Collects the start-up checks, which finish at different times, into one line; every failure is a warning with its reason.
    private static final class SelfCheckReport {
        private int groupsLeft;
        private int passed;
        private int failed;

        SelfCheckReport(int groups) {
            this.groupsLeft = groups;
        }

        // A capability check: null problem means it works.
        synchronized void check(String name, String problem, String consequence) {
            if (problem == null) {
                passed++;
            } else {
                fail(name, problem + " (" + consequence + ")");
            }
        }

        synchronized void pass(int count) {
            passed += count;
        }

        synchronized void fail(String name, String reason) {
            failed++;
            Log.warning("Raytrace self-check failed: " + name + " - " + reason);
        }

        // One group of checks has reported; after the last one the summary is printed.
        synchronized void groupDone() {
            if (--groupsLeft > 0) {
                return;
            }
            if (failed == 0) {
                Log.info("Raytrace self-checks passed (" + passed + ").");
            } else {
                Log.warning("Raytrace self-checks: " + failed + " failed, " + passed + " passed - the protection may not work fully (see the warnings above).");
            }
        }
    }

    // Runs the built-in self-checks shortly after start-up.
    private void runSelfTestLater(SelfCheckReport report) {
        Tasks.runLater(() -> {
            try {
                for (RayMathSelfTest.Result result : RayMathSelfTest.run()) {
                    if (result.passed()) {
                        report.pass(1);
                    } else {
                        report.fail("ray math: " + result.name(), result.detail().isEmpty() ? "wrong result" : result.detail());
                    }
                }
                for (NativePacketSelfTest.Result result : NativePacketSelfTest.run()) {
                    if (result.passed()) {
                        report.pass(1);
                    } else {
                        report.fail("block-update copy: " + result.name(), result.detail().isEmpty() ? "wrong result" : result.detail());
                    }
                }
            } catch (Throwable throwable) {
                report.fail("ray math and block updates", "could not run: " + throwable);
            }
            report.groupDone();
            try {
                List<String> checked = new ArrayList<>();
                List<String> problems = RaytraceEngine.packetReadProblems(checked);
                report.pass(checked.size() - problems.size());
                for (String problem : problems) {
                    report.fail("packet read", problem + " (what it carries is not hidden)");
                }
            } catch (Throwable throwable) {
                report.fail("packet read", "could not run: " + throwable);
            }
            report.groupDone();
            runChunkMaskSelfTest(report);
            runCoverageSelfTest(report);
            runVisibilitySelfTest(report);
        }, 100L);
    }

    // Reproduces issue #2: players invisible after respawn/teleport on an open platform at y=96.
    private void runVisibilitySelfTest(SelfCheckReport report) {
        RaytraceConfig current = config;
        YamlSection grids = current == null ? null : current.gridsSection();
        try {
            for (VisibilitySelfCheck.Result result : VisibilitySelfCheck.run(grids)) {
                if (result.passed()) {
                    report.pass(1);
                } else {
                    report.fail("player visibility: " + result.name(), result.detail());
                }
            }
        } catch (Throwable throwable) {
            report.fail("player visibility", "could not run: " + throwable);
        }
        report.groupDone();
    }

    // With the configured grid: a deep shaft's far walls must turn real for an idle player, nothing behind them. Off-thread.
    private void runCoverageSelfTest(SelfCheckReport report) {
        RaytraceConfig current = config;
        YamlSection grids = current == null ? null : current.gridsSection();
        Tasks.runAsync(() -> {
            try {
                for (FrontierSelfCheck.Outcome outcome : FrontierSelfCheck.run(grids)) {
                    if (outcome.passed()) {
                        report.pass(1);
                    } else {
                        report.fail("ray coverage for " + outcome.shaft(), outcome.refined() + " of " + outcome.visible() + " visible far wall cells revealed, " + outcome.leaks() + " cells behind walls");
                    }
                }
            } catch (Throwable throwable) {
                report.fail("ray coverage", "could not run: " + throwable);
            }
            report.groupDone();
        });
    }

    // Encodes, masks and decodes a real chunk of the overworld (main thread).
    private void runChunkMaskSelfTest(SelfCheckReport report) {
        try {
            GameWorld world = GameWorld.of(Game.overworld());
            RaytraceEngine current = engine;
            if (world == null || current == null) {
                // Nothing to test it on: not a failure.
                report.groupDone();
                return;
            }
            try {
                ChunkMaskSelfTest.Result result = ChunkMaskSelfTest.run(current.palettedContainerFactory(), world);
                if (result.passed()) {
                    report.pass(1);
                } else {
                    report.fail("chunk masking", result.detail() + " (the terrain is NOT masked in the chunk data)");
                }
            } catch (Throwable throwable) {
                report.fail("chunk masking", "could not run: " + throwable);
            }
            try {
                int[] spawn = world.spawn();
                report.check("air-section shortcut", NmsBlockReader.airSectionProblem(world, spawn[0] >> 4, spawn[2] >> 4), "rays read every block of empty sections, so scans in big open spaces cost more");
            } catch (Throwable throwable) {
                report.fail("air-section shortcut", "could not run: " + throwable);
            }
        } catch (RuntimeException exception) {
            report.fail("chunk masking", "could not run: " + exception);
        }
        report.groupDone();
    }

    // config/raytrace/config.yml of the server, through the loader's own config directory.
    private static Path configPath() {
        for (String className : new String[]{"net.minecraftforge.fml.loading.FMLPaths"}) {
            try {
                Class<?> paths = Class.forName(className, true, RaytraceEntryPoint.class.getClassLoader());
                Object configDir = paths.getField("CONFIGDIR").get(null);
                Object path = configDir.getClass().getMethod("relative").invoke(configDir);
                if (path instanceof Path directory) {
                    return directory.resolve("raytrace").resolve("config.yml");
                }
            } catch (ReflectiveOperationException | RuntimeException | LinkageError missing) {
                // the other loader
            }
        }
        Log.warning("Raytrace could not find the loader's config directory, using config/ next to the server.");
        return Path.of("config", "raytrace", "config.yml");
    }

    private static String modVersion() {
        return property("version", "?");
    }

    private static String buildStamp() {
        return property("built", "unknown");
    }

    private static String property(String name, String fallback) {
        try (java.io.InputStream stream = RaytraceEntryPoint.class.getClassLoader().getResourceAsStream("raytrace/build.properties")) {
            if (stream == null) {
                return fallback;
            }
            java.util.Properties properties = new java.util.Properties();
            properties.load(stream);
            String value = properties.getProperty(name);
            return value == null || value.isBlank() ? fallback : value.trim();
        } catch (Exception exception) {
            return fallback;
        }
    }
}
