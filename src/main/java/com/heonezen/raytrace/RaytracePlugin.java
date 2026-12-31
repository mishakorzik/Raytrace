package com.heonezen.raytrace;

import com.heonezen.raytrace.api.RaytraceAPI;
import com.heonezen.raytrace.command.RaytraceCommand;
import com.heonezen.raytrace.config.RaytraceConfig;
import com.heonezen.raytrace.diagnostics.ChunkMaskSelfTest;
import com.heonezen.raytrace.diagnostics.NativePacketSelfTest;
import com.heonezen.raytrace.diagnostics.RayMathSelfTest;
import com.heonezen.raytrace.engine.RaytraceEngine;
import com.heonezen.raytrace.listener.PlayerActivityListener;
import com.heonezen.raytrace.protocol.NativeProtocol;
import com.heonezen.raytrace.util.UpdateCheck;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.List;

// Packet-level anti-ESP and anti-Xray protection for Paper and Folia.
public final class RaytracePlugin extends JavaPlugin {

    private RaytraceConfig config;
    private RaytraceEngine engine;
    private String buildStamp = "unknown";

    @Override
    @SuppressWarnings("deprecation")
    public void onEnable() {
        this.buildStamp = readBuildStamp();
        this.config = new RaytraceConfig(this);
        this.engine = new RaytraceEngine(this, config);

        // No other plugin is needed: each player's connection gets its own packet handler (see RaytraceEngine#installNativeHandler).
        Bukkit.getPluginManager().registerEvents(new PlayerActivityListener(config, engine), this);
        registerPostRespawnListener();

        RaytraceCommand command = new RaytraceCommand(config, engine);
        PluginCommand pluginCommand = getCommand("raytrace");
        if (pluginCommand != null) {
            pluginCommand.setExecutor(command);
            pluginCommand.setTabCompleter(command);
        }

        RaytraceAPI.setInstance(new RaytraceAPI(engine, config));
        engine.start();
        // A few lines on every start, so the log always shows which build runs and what it protects.
        getLogger().info("Raytrace " + getDescription().getVersion() + " enabled (built " + buildStamp + ")");
        getLogger().info("  Worlds: " + worldNames(config.protectedWorlds()));
        getLogger().info("  Cell size: blocks " + config.blockGrid().size() + ", entities " + config.entityGrid().size());
        getLogger().info("  Permissions: raytrace.admin (operators by default), raytrace.bypass (nobody by default)");
        if (config.checkForUpdate()) {
            UpdateCheck.check(getDescription().getVersion(), message -> getLogger().info(message), message -> getLogger().warning(message));
        }

        SelfCheckReport report = new SelfCheckReport(6);
        // What this server's internals allow: each problem is a warning of its own, each working part one passed check.
        report.check("chunk masking support", engine.chunkMaskingProblem(), "the terrain is sent unmasked; mobs, players and effects are still hidden");
        report.check("block-change packets", engine.blockUpdateSupportProblem(), "hidden block changes are dropped, and visible changes bundled with them may be missed until the next chunk update");
        report.check("positional effects", engine.effectPositionSupportProblem(), "sounds, particles, explosions and block events may reveal hidden activity");
        report.check("entity spawn filter", NativeProtocol.entitySpawnSupportProblem(), "a hidden entity may be visible for a moment before the scan removes it");
        report.check("entity tracker", com.heonezen.raytrace.util.Tracker.problem(), "hidden entities fall back to Player#hideEntity/showEntity instead of direct tracker resend");
        report.check("block shapes", com.heonezen.raytrace.util.NmsBlockReader.shapesAvailable() ? null : com.heonezen.raytrace.util.NmsBlockReader.shapeFailure(), "partial blocks (stairs, slabs) count as full blocks");
        report.check("light resend", com.heonezen.raytrace.util.NmsBlockReader.lightUpdateProblem(), "terrain that turns real keeps the dark light of its mask until the server sends light there again");
        report.check("packet bundles", engine.bundleSupportProblem(), "spawns inside bundles may be visible for a moment");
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

    // Collects the start-up checks, which finish on different threads, into one line; every failure is a warning with its reason.
    private final class SelfCheckReport {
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
            getLogger().warning("Raytrace self-check failed: " + name + " - " + reason);
        }

        // One group of checks has reported; after the last one the summary is printed.
        synchronized void groupDone() {
            if (--groupsLeft > 0) {
                return;
            }
            if (failed == 0) {
                getLogger().info("Raytrace self-checks passed (" + passed + ").");
            } else {
                getLogger().warning("Raytrace self-checks: " + failed + " failed, " + passed + " passed - the protection may not work fully (see the warnings above).");
            }
        }
    }

    // Runs the built-in self-check shortly after startup, once block mappings are loaded.
    private void runSelfTestLater(SelfCheckReport report) {
        com.heonezen.raytrace.compat.Scheduling.runLater(this, () -> {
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
                List<String> checked = new java.util.ArrayList<>();
                List<String> problems = com.heonezen.raytrace.engine.RaytraceEngine.packetReadProblems(checked);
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
        org.bukkit.configuration.ConfigurationSection grids = getConfig().getConfigurationSection("grids");
        try {
            for (com.heonezen.raytrace.engine.VisibilitySelfCheck.Result result : com.heonezen.raytrace.engine.VisibilitySelfCheck.run(this, grids)) {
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

    // With the configured grid: a deep shaft's far walls must turn real for an idle player, nothing behind them. Runs off-thread.
    private void runCoverageSelfTest(SelfCheckReport report) {
        org.bukkit.configuration.ConfigurationSection grids = getConfig().getConfigurationSection("grids");
        com.heonezen.raytrace.compat.Scheduling.runAsync(this, () -> {
            try {
                for (com.heonezen.raytrace.engine.FrontierSelfCheck.Outcome outcome : com.heonezen.raytrace.engine.FrontierSelfCheck.run(this, grids)) {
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

    // Encodes, masks and decodes a real chunk on the region that owns it.
    private void runChunkMaskSelfTest(SelfCheckReport report) {
        try {
            World testWorld = null;
            for (World candidate : Bukkit.getWorlds()) {
                if (candidate.getEnvironment() == World.Environment.NORMAL) {
                    testWorld = candidate;
                    break;
                }
            }
            if (testWorld == null) {
                // Nothing to test it on: not a failure.
                report.groupDone();
                return;
            }
            World world = testWorld;
            Location spawn = world.getSpawnLocation();
            com.heonezen.raytrace.compat.Scheduling.runAt(this, spawn, () -> {
                try {
                    ChunkMaskSelfTest.Result result = ChunkMaskSelfTest.run(engine.palettedContainerFactory(), world);
                    if (result.passed()) {
                        report.pass(1);
                    } else {
                        report.fail("chunk masking", result.detail() + " (the terrain is NOT masked in the chunk data)");
                    }
                } catch (Throwable throwable) {
                    report.fail("chunk masking", "could not run: " + throwable);
                }
                try {
                    report.check("air-section shortcut", com.heonezen.raytrace.util.NmsBlockReader.airSectionProblem(world, spawn.getBlockX() >> 4, spawn.getBlockZ() >> 4), "rays read every block of empty sections, so scans in big open spaces cost more");
                } catch (Throwable throwable) {
                    report.fail("air-section shortcut", "could not run: " + throwable);
                }
                report.groupDone();
            });
        } catch (RuntimeException exception) {
            report.fail("chunk masking", "could not be scheduled on the world region: " + exception);
            report.groupDone();
        }
    }

    private void registerPostRespawnListener() {
        try {
            Class<? extends org.bukkit.event.Event> postRespawn = Class
                    .forName("com.destroystokyo.paper.event.player.PlayerPostRespawnEvent")
                    .asSubclass(org.bukkit.event.Event.class);
            java.lang.reflect.Method getPlayer = postRespawn.getMethod("getPlayer");
            Bukkit.getPluginManager().registerEvent(
                    postRespawn,
                    new org.bukkit.event.Listener() {},
                    org.bukkit.event.EventPriority.MONITOR,
                    (listener, event) -> {
                        try {
                            Object player = getPlayer.invoke(event);
                            if (player instanceof org.bukkit.entity.Player bukkitPlayer) {
                                engine.resetPlayer(bukkitPlayer);
                            }
                        } catch (Throwable ignored) {
                            // keep running
                        }
                    },
                    this
            );
        } catch (LinkageError | ReflectiveOperationException ignored) {
            // Non-Paper server: PlayerRespawnEvent already runs with saved respawn bubble.
        }
    }

    private String readBuildStamp() {
        try (java.io.InputStream stream = getResource("build.properties")) {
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

    @Override
    public void onDisable() {
        RaytraceAPI.setInstance(null);
        if (engine != null) {
            engine.stop();
        }
    }

}

