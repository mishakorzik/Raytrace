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
import com.heonezen.raytrace.platform.FabricEvents;
import com.heonezen.raytrace.platform.Game;
import com.heonezen.raytrace.platform.GameWorld;
import com.heonezen.raytrace.platform.Handles;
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
import net.fabricmc.api.ModInitializer;
import net.fabricmc.loader.api.FabricLoader;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

// Packet-level anti-ESP and anti-Xray protection for Fabric servers, Minecraft 1.18 - 26.x, from one jar.
public final class RaytraceMod implements ModInitializer {

    private static final String LIFECYCLE = "net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents";
    private static final String TICKS = "net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents";
    private static final String CHUNKS = "net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents";
    private static final String CONNECTIONS = "net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents";
    private static final String BLOCK_BREAK = "net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents";
    private static final String USE_BLOCK = "net.fabricmc.fabric.api.event.player.UseBlockCallback";
    private static final String PLAYER_EVENTS = "net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents";
    // Renamed to the game's own wording ("level") with Fabric API for 26.1.
    private static final String[] WORLD_CHANGE = {"net.fabricmc.fabric.api.entity.event.v1.ServerEntityLevelChangeEvents", "net.fabricmc.fabric.api.entity.event.v1.ServerEntityWorldChangeEvents"};
    private static final String[] WORLD_CHANGE_FIELDS = {"AFTER_PLAYER_CHANGE_LEVEL", "AFTER_PLAYER_CHANGE_WORLD"};
    // Command API v2 since 1.19; v1 on 1.18.
    private static final String[] COMMANDS = {"net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback", "net.fabricmc.fabric.api.command.v1.CommandRegistrationCallback"};

    private volatile RaytraceConfig config;
    private volatile RaytraceEngine engine;
    // Fabric API events that could not be registered: each is a self-check failure.
    private final List<String> eventProblems = new ArrayList<>();
    // Made once: a lambda written at the call site would be a new object on every tick.
    private final Placements.Reveal reveal = this::revealIfMasked;

    @Override
    public void onInitialize() {
        // Only events are registered here: the game's registries are not complete yet. Everything else starts with the server.
        event(FabricEvents.listen(LIFECYCLE, "SERVER_STARTED", null, arguments -> {
            onServerStarted(arguments[0]);
            return null;
        }), "server start", true);
        event(FabricEvents.listen(LIFECYCLE, "SERVER_STOPPING", null, arguments -> {
            onServerStopping();
            return null;
        }), "server stop", true);
        event(FabricEvents.listen(TICKS, "START_SERVER_TICK", null, arguments -> {
            onTickStart();
            return null;
        }), "server tick", true);
        event(FabricEvents.listen(CONNECTIONS, "INIT", null, arguments -> {
            RaytraceEngine current = engine;
            if (current != null) {
                current.onConnectionInit(arguments[0]);
            }
            return null;
        }), "connection start (the first chunks of a joining player go out before the packet handler is in place)", false);
        event(FabricEvents.listen(CONNECTIONS, "JOIN", null, arguments -> {
            RaytraceEngine current = engine;
            if (current != null) {
                Object player = Game.listenerPlayer(arguments[0]);
                if (player != null) {
                    current.onJoin(player);
                }
            }
            return null;
        }), "player join", true);
        event(FabricEvents.listen(CONNECTIONS, "DISCONNECT", null, arguments -> {
            RaytraceEngine current = engine;
            if (current != null) {
                current.onQuit(Game.uuid(Game.listenerPlayer(arguments[0])));
            }
            return null;
        }), "player quit", false);
        event(FabricEvents.listen(CHUNKS, "CHUNK_UNLOAD", null, arguments -> {
            RaytraceEngine current = engine;
            GameWorld world = GameWorld.of(arguments[0]);
            Object position = arguments.length > 1 ? NativeProtocol.invokeIfPresent(arguments[1], "getPos") : null;
            if (current != null && world != null && position != null) {
                Number x = NativeProtocol.readNumber(position, "x", "getX");
                Number z = NativeProtocol.readNumber(position, "z", "getZ");
                if (x != null && z != null) {
                    current.onChunkUnload(world, x.intValue(), z.intValue());
                }
            }
            return null;
        }), "chunk unload (earned cells of unloaded chunks are kept until the player moves away)", false);
        event(FabricEvents.listen(BLOCK_BREAK, "AFTER", null, arguments -> {
            Object player = arguments[1];
            int[] position = Placements.blockPos(arguments[2]);
            if (Game.isServerPlayer(player) && position != null) {
                revealIfMasked(player, position[0], position[1], position[2]);
            }
            return null;
        }), "block break (a mined block next to hidden terrain shows a moment later)", false);
        Object pass = Handles.staticValue("net.minecraft.world.InteractionResult", "PASS");
        event(pass == null ? "InteractionResult.PASS was not found" : FabricEvents.listen(USE_BLOCK, "EVENT", pass, arguments -> {
            if (engine != null && Game.isServerPlayer(arguments[0])) {
                Placements.remember(arguments[0], arguments[3]);
            }
            return pass;
        }), "block placement (a block placed into hidden terrain shows a moment later)", false);
        event(FabricEvents.listen(PLAYER_EVENTS, "AFTER_RESPAWN", null, arguments -> {
            RaytraceEngine current = engine;
            if (current != null) {
                current.resetPlayer(arguments[1], true);
            }
            return null;
        }), "respawn", false);
        event(FabricEvents.listen(WORLD_CHANGE, WORLD_CHANGE_FIELDS, null, arguments -> {
            RaytraceEngine current = engine;
            if (current != null) {
                current.resetPlayer(arguments[0]);
            }
            return null;
        }), "world change", false);
        event(FabricEvents.listen(COMMANDS, new String[]{"EVENT"}, null, arguments -> {
            @SuppressWarnings("unchecked")
            CommandDispatcher<Object> dispatcher = (CommandDispatcher<Object>) arguments[0];
            RaytraceCommand.register(dispatcher, this::commandTarget);
            return null;
        }), "commands (/raytrace)", false);
    }

    private void event(String problem, String what, boolean essential) {
        if (problem == null) {
            return;
        }
        String line = what + ": " + problem;
        if (essential) {
            Log.severe("Raytrace cannot run without the Fabric API event for " + line + ". Install Fabric API for this Minecraft version.");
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
        Game.setServer(server);
        String mappingProblem = Mappings.problem();
        if (mappingProblem != null) {
            Log.warning("Raytrace: " + mappingProblem);
        }
        String blockProblem = BlockStates.init();
        Path file = FabricLoader.getInstance().getConfigDir().resolve("raytrace").resolve("config.yml");
        RaytraceConfig loaded = new RaytraceConfig(file);
        int surveyed = EntityTypes.survey(Game.overworld());
        RaytraceEngine created = new RaytraceEngine(loaded);
        config = loaded;
        engine = created;
        RaytraceAPI.setInstance(new RaytraceAPI(created, loaded));
        created.start();
        // A few lines on every start, so the log always shows which build runs and what it protects.
        Log.info("Raytrace " + modVersion() + " enabled on Minecraft " + Mappings.gameVersion() + " (" + (Mappings.active() ? "intermediary names" : "Mojang names") + ", built " + buildStamp() + ")");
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
                report.check("Fabric API event", problem, "that part of the protection reacts only on the next scan");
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

    private static String modVersion() {
        return FabricLoader.getInstance().getModContainer("raytrace").map(container -> container.getMetadata().getVersion().getFriendlyString()).orElse("?");
    }

    private static String buildStamp() {
        try (java.io.InputStream stream = RaytraceMod.class.getClassLoader().getResourceAsStream("raytrace/build.properties")) {
            if (stream == null) {
                return "unknown";
            }
            java.util.Properties properties = new java.util.Properties();
            properties.load(stream);
            String built = properties.getProperty("built");
            return built == null || built.isBlank() ? "unknown" : built.trim();
        } catch (Exception exception) {
            return "unknown";
        }
    }
}
