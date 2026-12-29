package com.heonezen.raytrace.engine;

import com.heonezen.raytrace.util.Mappings;
import com.heonezen.raytrace.config.GridSettings;
import com.heonezen.raytrace.config.RaytraceConfig;
import com.heonezen.raytrace.config.WorldSettings;
import com.heonezen.raytrace.protocol.NativeProtocol;
import com.heonezen.raytrace.util.BlockRay;
import com.heonezen.raytrace.util.CellPos;
import com.heonezen.raytrace.util.EntityKind;
import com.heonezen.raytrace.util.EntityKinds;
import com.heonezen.raytrace.util.EntitySnapshot;
import com.heonezen.raytrace.util.LongIntMap;
import com.heonezen.raytrace.util.NmsBlockReader;
import com.heonezen.raytrace.util.Tracker;
import com.heonezen.raytrace.compat.BlockChanges;
import com.heonezen.raytrace.compat.Scheduling;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Hanging;
import org.bukkit.entity.Item;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Vehicle;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;

// Terrain and entity visibility engine.
public final class RaytraceEngine {

    private static final long TICK_PERIOD = 1L;

    // Hard cap on the scan radius, regardless of view distance.
    private static final int ABSOLUTE_MAX_RADIUS_CHUNKS = 32;

    // Horizontal cones in yaw degrees; front is widest and back narrowest.
    private static final double FRONT_MIN_YAW = -85.0;
    private static final double FRONT_MAX_YAW = 85.0;
    private static final double SIDE_MIN_YAW = 85.0;
    private static final double SIDE_MAX_YAW = 155.0;
    private static final double BACK_MIN_YAW = 155.0;
    private static final double BACK_MAX_YAW = 205.0;
    private static final double VERTICAL_MIN_PITCH = -89.0;
    private static final double VERTICAL_MAX_PITCH = 89.0;

    private static final double FRONT_SPAN_DEGREES = FRONT_MAX_YAW - FRONT_MIN_YAW;
    private static final double SIDE_SPAN_DEGREES = SIDE_MAX_YAW - SIDE_MIN_YAW;
    private static final double BACK_SPAN_DEGREES = BACK_MAX_YAW - BACK_MIN_YAW;
    private static final double VERTICAL_SPAN_DEGREES = VERTICAL_MAX_PITCH - VERTICAL_MIN_PITCH;

    // One thin corner clip per entity ray, so grazing a corner is not counted as a wall.
    private static final int ENTITY_CORNER_SKIPS = 1;

    // Small body-sized safety bubble.
    private static final int BUBBLE_HORIZONTAL_BLOCKS = 2;
    private static final int BUBBLE_DOWN_BLOCKS = 3;
    private static final int BUBBLE_UP_BLOCKS = 1;

    // Horizontal and vertical spread of the focus rays, in degrees.
    private static final double FOCUS_HORIZONTAL_OFFSET_DEGREES = 20.0;
    private static final double FOCUS_VERTICAL_OFFSET_DEGREES = 14.0;
    // Crosshair plus four rays around it, as yaw/pitch offsets in degrees.
    private static final int[][] FOCUS_RAY_OFFSETS = {{0, 0}, {(int) FOCUS_HORIZONTAL_OFFSET_DEGREES, 0}, {(int) -FOCUS_HORIZONTAL_OFFSET_DEGREES, 0}, {0, (int) FOCUS_VERTICAL_OFFSET_DEGREES}, {0, (int) -FOCUS_VERTICAL_OFFSET_DEGREES}};
    // Cap on blocks the focus pass may examine per tick.
    private static final int FOCUS_STEP_BUDGET = 4_000;

    // Idle refinement: while the player stands still the pattern is cast again, shifted by these fractions of the ray spacing (yaw, pitch).
    static final double[][] REFINE_OFFSETS = {{0.0, 0.0}, {0.5, 0.0}, {0.0, 0.5}, {0.5, 0.5}};
    // Frontier growth works within 80 degrees of the crosshair: that covers the screen even at the maximum field of view on a 32:9 monitor.
    private static final double FRONTIER_VIEW_CONE_COS = Math.cos(Math.toRadians(80.0));

    // How often the (comparatively expensive) permission lookup is repeated.
    private static final long PERMISSION_INTERVAL_TICKS = 40L;
    // An unchanged entity verdict is reused for at most this many ticks.
    private static final long ENTITY_VERDICT_MAX_AGE_TICKS = 40L;
    // Movement below this (blocks, squared) of both viewer and entity keeps the old verdict.
    private static final double ENTITY_VERDICT_MOVE_SQ = 0.0625;
    // How long a known entity stays visible after a wall hides it (0.5 s), so corners do not flicker. Not for underground or new spawns.
    private static final long ENTITY_HIDE_DELAY_TICKS = 10L;
    // How long the per-column ceilings of a chunk are reused for masking decisions (3 seconds).
    private static final long CEILING_CACHE_NANOS = 3_000_000_000L;
    // A stale chunk ceiling is still a fine upper bound for skipping air cells (2 minutes).
    private static final long CEILING_BOUND_NANOS = 120_000_000_000L;
    // About 2 KB each: 16384 chunks (some 25 players' view areas apart) is at most about 34 MB.
    private static final int MAX_CEILING_ENTRIES_PER_WORLD = 16384;
    private static final int MAX_DEFERRED_CELLS = 4096;

    private final Plugin plugin;
    private final RaytraceConfig config;
    private final Map<UUID, PlayerState> states = new ConcurrentHashMap<>();
    private final Map<UUID, Scheduling.Task> tasks = new ConcurrentHashMap<>();
    private final Map<Material, BlockData> fakeBlockDataCache = new ConcurrentHashMap<>();
    private final Map<RayCounts, RayPlan> rayPlanCache = new ConcurrentHashMap<>();

    private final AtomicBoolean loggedFirstOcclusionFailure = new AtomicBoolean();
    private final AtomicBoolean loggedFirstNearbyFailure = new AtomicBoolean();
    private final AtomicBoolean loggedFirstTrackerFailure = new AtomicBoolean();
    private final AtomicBoolean loggedFirstBlockCopyFailure = new AtomicBoolean();
    private final AtomicBoolean loggedFirstChunkMaskFailure = new AtomicBoolean();
    private final AtomicBoolean loggedFirstBundleFailure = new AtomicBoolean();
    private final AtomicBoolean loggedDirectBlockFailure = new AtomicBoolean();
    private final AtomicBoolean nativeUnavailableLogged = new AtomicBoolean();

    // Set once the direct (server-state) block-change path fails; the Bukkit path takes over.
    private volatile boolean directBlockChangesBroken;

    // The masking ceiling per column of a chunk, as seen by the chunk packets (short-lived).
    private final Map<CeilingKey, CeilingEntry> ceilingCache = new ConcurrentHashMap<>();
    // The same data for point lookups (block updates, effects, entity checks), per world.
    private final Map<UUID, com.heonezen.raytrace.util.ConcurrentLongMap<CeilingEntry>> pointCeilings = new ConcurrentHashMap<>();
    // The server's own block state for each fake block material.
    private final Map<Material, Object> fakeStateCache = new ConcurrentHashMap<>();
    // The server's own factory for the block-state and biome containers of a section.
    private volatile Object palettedContainerFactory;

    private record CeilingKey(UUID world, int chunkX, int chunkZ) {}

    // Per-column ceilings of one chunk. maxHard bounds every masked Y in the chunk.
    record CeilingEntry(int[] ceilings, int[] oreCeilings, int maxHard, long expiresAt, long boundUntil) {}

    private static final int MAX_SENT_TOPS_PER_WORLD = 262_144;
    private static final double RECHECK_DISTANCE_SQ = 32.0 * 32.0;
    private static final int RECHECK_STEP_BUDGET = 16_384;
    private static final double NEAR_VALUABLE_DISTANCE_SQ = 16.0 * 16.0;
    private static final String[] TO_BLOW_FIELDS = {"toBlow"};

    private final Map<UUID, com.heonezen.raytrace.util.ConcurrentLongMap<SentTops>> sentTops = new ConcurrentHashMap<>();

    static final class SentTops {
        final short[] lowSoil;
        final short[] highHard;
        final int highMax;

        SentTops(short[] lowSoil, short[] highHard) {
            this.lowSoil = lowSoil;
            this.highHard = highHard;
            int max = Integer.MIN_VALUE;
            for (short value : highHard) {
                max = Math.max(max, value);
            }
            this.highMax = max;
        }

        static SentTops of(int[] soil, int[] hard) {
            short[] low = new short[256];
            short[] high = new short[256];
            for (int i = 0; i < 256; i++) {
                low[i] = clampY(soil[i]);
                high[i] = clampY(hard[i]);
            }
            return new SentTops(low, high);
        }

        boolean covers(int[] soil, int[] hard) {
            for (int i = 0; i < 256; i++) {
                if (clampY(soil[i]) < lowSoil[i] || clampY(hard[i]) > highHard[i]) {
                    return false;
                }
            }
            return true;
        }

        SentTops merge(int[] soil, int[] hard) {
            short[] low = lowSoil;
            short[] high = highHard;
            for (int i = 0; i < 256; i++) {
                short soilY = clampY(soil[i]);
                short hardY = clampY(hard[i]);
                if (soilY < low[i]) {
                    if (low == lowSoil) {
                        low = lowSoil.clone();
                    }
                    low[i] = soilY;
                }
                if (hardY > high[i]) {
                    if (high == highHard) {
                        high = highHard.clone();
                    }
                    high[i] = hardY;
                }
            }
            return low == lowSoil && high == highHard ? this : new SentTops(low, high);
        }

        private static short clampY(int y) {
            return (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, y));
        }
    }

    void noteSentTops(UUID worldId, int chunkX, int chunkZ, int[] soil, int[] hard) {
        com.heonezen.raytrace.util.ConcurrentLongMap<SentTops> perWorld = sentTops.computeIfAbsent(worldId, ignored -> new com.heonezen.raytrace.util.ConcurrentLongMap<>());
        long key = chunkKey(chunkX, chunkZ);
        SentTops current = perWorld.get(key);
        if (current != null && current.covers(soil, hard)) {
            return;
        }
        synchronized (perWorld) {
            current = perWorld.get(key);
            SentTops next = current == null ? SentTops.of(soil, hard) : current.merge(soil, hard);
            if (next == current) {
                return;
            }
            if (current == null && perWorld.size() >= MAX_SENT_TOPS_PER_WORLD) {
                perWorld.clear();
            }
            perWorld.put(key, next);
        }
    }

    SentTops sentTops(UUID worldId, int chunkX, int chunkZ) {
        com.heonezen.raytrace.util.ConcurrentLongMap<SentTops> perWorld = sentTops.get(worldId);
        return perWorld == null ? null : perWorld.get(chunkKey(chunkX, chunkZ));
    }

    public RaytraceEngine(Plugin plugin, RaytraceConfig config) {
        this.plugin = plugin;
        this.config = config;
    }

    public void start() {
        Map<UUID, Set<Long>> refreshed = new ConcurrentHashMap<>();
        for (Player player : Bukkit.getOnlinePlayers()) {
            // Folia: run on the player's own scheduler; the enable thread may not touch their chunks.
            Scheduling.runFor(plugin, player, () -> {
                onJoin(player);
                World world = player.getWorld();
                if (states.containsKey(player.getUniqueId()) && config.worldSettings(world).terrainMaskingEnabled()) {
                    refreshChunksAround(player, world, refreshed.computeIfAbsent(world.getUID(), ignored -> ConcurrentHashMap.newKeySet()));
                }
            });
        }
    }

    public void stop() {
        for (Scheduling.Task task : tasks.values()) {
            task.cancel();
        }
        tasks.clear();
        for (PlayerState state : states.values()) {
            try {
                // Hand every withheld entity back, then take the handler out of the pipeline.
                for (PlayerState.HiddenEntity hidden : List.copyOf(state.hiddenEntities())) {
                    state.unhideEntity(hidden.id);
                    replaySpawn(state, hidden);
                }
            } catch (RuntimeException exception) {
                plugin.getLogger().log(Level.FINE, "Could not restore hidden entities on shutdown", exception);
            }
            NativeProtocol.uninstall(state.channel());
        }
        if (!serverStopping()) {
            restoreRealTerrain();
        }
        states.clear();
        ceilingCache.clear();
        pointCeilings.clear();
        sentTops.clear();
    }

    private static boolean serverStopping() {
        try {
            return Bukkit.isStopping();
        } catch (Throwable throwable) {
            return true;
        }
    }

    private void restoreRealTerrain() {
        Map<UUID, Set<Long>> refreshed = new HashMap<>();
        for (Player player : Bukkit.getOnlinePlayers()) {
            try {
                PlayerState state = states.get(player.getUniqueId());
                World world = player.getWorld();
                if (state == null || state.bypassed() || !config.worldSettings(world).terrainMaskingEnabled()) {
                    continue;
                }
                refreshChunksAround(player, world, refreshed.computeIfAbsent(world.getUID(), ignored -> new java.util.HashSet<>()));
            } catch (RuntimeException exception) {
                plugin.getLogger().log(Level.FINE, "Could not resend real terrain to " + player.getName(), exception);
            }
        }
    }

    private void refreshChunksAround(Player player, World world, Set<Long> done) {
        int radius = effectiveScanRadius(player, world);
        Location location = player.getLocation();
        int centerX = location.getBlockX() >> 4;
        int centerZ = location.getBlockZ() >> 4;
        for (int chunkX = centerX - radius; chunkX <= centerX + radius; chunkX++) {
            for (int chunkZ = centerZ - radius; chunkZ <= centerZ + radius; chunkZ++) {
                if (!done.add(chunkKey(chunkX, chunkZ))) {
                    continue;
                }
                if (Scheduling.ownsChunk(world, chunkX, chunkZ)) {
                    refreshChunk(world, chunkX, chunkZ);
                } else if (plugin.isEnabled()) {
                    int x = chunkX;
                    int z = chunkZ;
                    Scheduling.runAt(plugin, new Location(world, (x << 4) + 8, 0, (z << 4) + 8), () -> refreshChunk(world, x, z));
                }
            }
        }
    }

    @SuppressWarnings("deprecation")
    private static void refreshChunk(World world, int chunkX, int chunkZ) {
        try {
            if (world.isChunkLoaded(chunkX, chunkZ)) {
                world.refreshChunk(chunkX, chunkZ);
            }
        } catch (RuntimeException ignored) {
        }
    }

    public void onJoin(Player player) {
        PlayerState state = states.computeIfAbsent(player.getUniqueId(), ignored -> new PlayerState());
        Location eye = player.getEyeLocation();
        state.setWorld(eye.getWorld());
        state.setSpectator(player.getGameMode() == GameMode.SPECTATOR);
        state.setPermissionBypass(player.hasPermission("raytrace.bypass"));
        state.updateEye(eye.getX(), eye.getY(), eye.getZ());
        state.setViewerId(player.getEntityId());
        if (!installNativeHandler(player, state)) {
            // Without the packet handler nothing is masked, so the scans would be wasted work.
            states.remove(player.getUniqueId(), state);
            return;
        }
        if (eye.getWorld() != null) {
            immediateBubbleReveal(player, state, config.worldSettings(eye.getWorld()), eye.getWorld(), eye.getX(), eye.getY(), eye.getZ());
        }
        startTask(player, state);
    }

    public void onQuit(Player player) {
        Scheduling.Task task = tasks.remove(player.getUniqueId());
        if (task != null) {
            task.cancel();
        }
        PlayerState state = states.remove(player.getUniqueId());
        if (state != null) {
            // The client is gone: there is nobody to hand hidden entities back to.
            state.clearEntities();
        }
    }

    private void retire(UUID playerId, PlayerState state) {
        if (!states.remove(playerId, state)) {
            return;
        }
        Scheduling.Task task = tasks.remove(playerId);
        if (task != null) {
            task.cancel();
        }
        state.clearEntities();
    }

    // Full reset after a world change or respawn; same-world teleports keep what was earned.
    public void resetPlayer(Player player) {
        resetPlayer(player, null, false);
    }

    // Reset after a teleport, respawn or world change.
    public void resetPlayer(Player player, Location destination) {
        resetPlayer(player, destination, false);
    }

    public void resetPlayer(Player player, Location destination, boolean respawn) {
        PlayerState state = states.get(player.getUniqueId());
        if (state == null) {
            return;
        }
        World newWorld = destination != null && destination.getWorld() != null ? destination.getWorld() : player.getWorld();
        World oldWorld = state.world();
        boolean worldChanged = oldWorld == null || !oldWorld.getUID().equals(newWorld.getUID());
        if (worldChanged) {
            // A different world: nothing earned or hidden carries over, and the client has already dropped every entity it knew.
            state.clear();
        } else {
            state.invalidateFocus();
        }
        state.setWorld(newWorld);
        double ex;
        double ey;
        double ez;
        if (destination != null) {
            ex = destination.getX();
            ey = destination.getY() + player.getEyeHeight();
            ez = destination.getZ();
        } else {
            Location eye = player.getEyeLocation();
            ex = eye.getX();
            ey = eye.getY();
            ez = eye.getZ();
        }
        state.updateEye(ex, ey, ez);
        // Apply the new surroundings immediately, before the client can mispredict collision.
        immediateBubbleReveal(player, state, config.worldSettings(newWorld), newWorld, ex, ey, ez, respawn);
    }

    // Full reload after a config change: every player's terrain is re-masked and earned again, on their own scheduler.
    public void reloadAllPlayers() {
        reloadAllPlayers(config.worldsSnapshot());
    }

    public void reloadAllPlayers(Map<String, WorldSettings> before) {
        Map<UUID, Set<Long>> refreshed = new ConcurrentHashMap<>();
        for (Player player : Bukkit.getOnlinePlayers()) {
            Scheduling.runFor(plugin, player, () -> reloadPlayer(player, before, refreshed));
        }
    }

    private void reloadPlayer(Player player, Map<String, WorldSettings> before, Map<UUID, Set<Long>> refreshed) {
        PlayerState state = states.get(player.getUniqueId());
        if (state == null) {
            return;
        }
        World world = player.getWorld();
        WorldSettings worldSettings = config.worldSettings(world);
        boolean maskChanged = !RaytraceConfig.settingsIn(before, world.getName()).sameTerrainMask(worldSettings);
        Location eye = player.getEyeLocation();
        state.setWorld(world);
        state.updateEye(eye.getX(), eye.getY(), eye.getZ());
        // Re-mask everything the viewer had earned, then earn again from the new settings.
        revealHiddenEntities(player, state);
        Set<CellPos> earned = state.forgetInside();
        if (maskChanged) {
            refreshChunksAround(player, world, refreshed.computeIfAbsent(world.getUID(), ignored -> ConcurrentHashMap.newKeySet()));
        } else if (!earned.isEmpty() && worldSettings.terrainMaskingEnabled() && !state.bypassed()) {
            sendCellChanges(player, state, world, worldSettings, new ArrayList<>(earned), false);
        }
        if (state.hasHiddenEntities()) {
            // Should be empty after revealHiddenEntities, kept for safety.
            revealHiddenEntities(player, state);
        }
        state.invalidateFocus();
        if (worldSettings.terrainMaskingEnabled()) {
            immediateBubbleReveal(player, state, worldSettings, world, eye.getX(), eye.getY(), eye.getZ());
        }
        if (worldSettings.enabled() && !state.bypassed()) {
            // Earliest possible scan on the next scheduled tick (eye already updated).
            state.invalidateScan();
        }
    }


    // Drops world-derived caches that depend on configuration.
    public void clearConfigCaches() {
        ceilingCache.clear();
        pointCeilings.clear();
    }

    public void onChunkUnload(World world, int chunkX, int chunkZ) {
        UUID worldId = world.getUID();
        for (PlayerState state : states.values()) {
            World stateWorld = state.world();
            // Cells belong to the world the player is in; a chunk of another dimension at the same coordinates must not erase them.
            if (stateWorld != null && stateWorld.getUID().equals(worldId)) {
                state.forgetColumn(chunkX, chunkZ);
                state.forgetUnmaskedChunk(chunkX, chunkZ);
            }
        }
        com.heonezen.raytrace.util.ConcurrentLongMap<CeilingEntry> perWorld = pointCeilings.get(worldId);
        if (perWorld != null) {
            perWorld.remove(chunkKey(chunkX, chunkZ));
        }
        com.heonezen.raytrace.util.ConcurrentLongMap<SentTops> tops = sentTops.get(worldId);
        if (tops != null) {
            tops.remove(chunkKey(chunkX, chunkZ));
        }
        ceilingCache.remove(new CeilingKey(worldId, chunkX, chunkZ));
    }

    private void startTask(Player player, PlayerState state) {
        Scheduling.Task existing = tasks.remove(player.getUniqueId());
        if (existing != null) {
            existing.cancel();
        }
        UUID playerId = player.getUniqueId();
        Scheduling.Task task = Scheduling.repeatFor(plugin, player, () -> tick(player, state), () -> retire(playerId, state), 1L, TICK_PERIOD);
        if (task != null) {
            tasks.put(player.getUniqueId(), task);
        }
    }

    private void tick(Player player, PlayerState state) {
        if (!player.isOnline()) {
            return;
        }
        state.incrementTick();
        try {
            tickInternal(player, state);
        } catch (Throwable throwable) {
            // Keep the task alive: one bad call must not end protection. Repeated failures are logged at most every 30 s.
            long now = System.nanoTime();
            long next = nextTickFailureLog.get();
            if (now - next >= 0 && nextTickFailureLog.compareAndSet(next, now + TICK_FAILURE_LOG_INTERVAL_NANOS)) {
                long suppressed = suppressedTickFailures.getAndSet(0);
                plugin.getLogger().log(Level.WARNING, "Raytrace tick failed for " + player.getName() + (suppressed > 0 ? " (" + suppressed + " similar failures were not logged)" : ""), throwable);
            } else {
                suppressedTickFailures.incrementAndGet();
            }
        }
    }

    // Per-thread time budgets for the terrain and entity scans of all players together.
    private final ScanBudget terrainBudget = new ScanBudget();
    private final ScanBudget entityBudget = new ScanBudget();
    // A scan is not started with less than this left in the shared budget.
    private static final long MIN_SCAN_NANOS = 150_000L;

    private static final long TICK_FAILURE_LOG_INTERVAL_NANOS = 30_000_000_000L;
    // How long (in plugin ticks) the client's and the player's world may disagree before the player's world is taken.
    private static final int WORLD_MISMATCH_GRACE_TICKS = 100;
    private final java.util.concurrent.atomic.AtomicLong nextTickFailureLog = new java.util.concurrent.atomic.AtomicLong(System.nanoTime());
    private final java.util.concurrent.atomic.AtomicLong suppressedTickFailures = new java.util.concurrent.atomic.AtomicLong();

    private void tickInternal(Player player, PlayerState state) {
        // One location read per tick; everything below works from it.
        Location eye = player.getEyeLocation();
        World world = eye.getWorld();
        if (world == null) {
            return;
        }
        boolean clientReset = state.takeClientReset();
        if (clientReset) {
            // The client dropped its world on the Netty thread: drop the scans' pending cells and verdicts as well.
            state.clearVisibleCells();
            state.clearPendingBubble();
            state.finishEntityPass();
        }
        // The packet stream decides which world the client is in. Between the player moving on the server and the
        // respawn packet reaching the Netty thread the two differ, and nothing may be revealed from either world.
        World clientWorld = state.world();
        boolean mismatch = clientWorld != null && clientWorld != world && !clientWorld.getUID().equals(world.getUID());
        if (mismatch && state.noteWorldMismatch(true) < WORLD_MISMATCH_GRACE_TICKS) {
            return;
        }
        if (!mismatch) {
            state.noteWorldMismatch(false);
        }
        if (clientWorld == null || mismatch) {
            // No respawn packet named the world (or it was never readable): follow the player.
            state.setWorld(world);
        }
        state.updateEye(eye.getX(), eye.getY(), eye.getZ());
        Entity vehicle = player.getVehicle();
        state.setVehicleId(vehicle == null ? -1 : vehicle.getEntityId());
        state.setViewerId(player.getEntityId());
        refreshBypass(player, state, world);

        WorldSettings worldSettings = config.worldSettings(world);
        if (!worldSettings.enabled() || state.bypassed()) {
            if (state.hasHiddenEntities()) {
                revealHiddenEntities(player, state);
            }
            return;
        }

        if (worldSettings.terrainMaskingEnabled()) {
            if (clientReset) {
                immediateBubbleReveal(player, state, worldSettings, world, eye.getX(), eye.getY(), eye.getZ(), false);
            }
            // Cheap look-direction pass, skipped while the player neither moves nor turns, then the throttled full scan.
            if (state.shouldRunFocus(eye.getX(), eye.getY(), eye.getZ(), eye.getYaw(), eye.getPitch())) {
                // Never skipped (it is what the player looks at), but its time counts too.
                long started = System.nanoTime();
                revealFocusCells(player, state, worldSettings, world, eye);
                terrainBudget.spend(System.nanoTime() - started);
            }
            if (state.hasHiddenChanges()) {
                long started = System.nanoTime();
                recheckHiddenChanges(player, state, worldSettings, world, eye);
                terrainBudget.spend(System.nanoTime() - started);
            }
            refreshVisibleCells(player, state, worldSettings, world, eye);
        }
        refreshEntityVisibility(player, state, worldSettings, world, eye);
    }

    // Spectators are exempt; the permission is looked up only every couple of seconds.
    private void refreshBypass(Player player, PlayerState state, World world) {
        boolean was = state.bypassed();
        state.setSpectator(player.getGameMode() == GameMode.SPECTATOR);
        if (state.shouldRefreshPermission(PERMISSION_INTERVAL_TICKS)) {
            state.setPermissionBypass(player.hasPermission("raytrace.bypass"));
        }
        boolean now = state.bypassed();
        if (was != now) {
            if (now) {
                revealHiddenEntities(player, state);
            } else {
                state.clearVisibleCells();
                state.knowUnmaskedChunks(BlockRay.floor(state.eyeX()) >> 4, BlockRay.floor(state.eyeZ()) >> 4, effectiveScanRadius(player, world), config.blockGrid().size());
            }
        }
    }

    private void recheckHiddenChanges(Player player, PlayerState state, WorldSettings worldSettings, World world, Location eye) {
        long[] changes = state.hiddenChangeScratch;
        int count = state.takeHiddenChanges(changes);
        if (count == 0) {
            return;
        }
        GridSettings.BlockGrid grid = config.blockGrid();
        int size = grid.size();
        int depthLimit = config.entityGrid().occlusionBlocks();
        double ex = eye.getX();
        double ey = eye.getY();
        double ez = eye.getZ();
        RayContext ctx = state.focusContext == null ? (state.focusContext = new RayContext(world, worldSettings, grid, RECHECK_STEP_BUDGET, Long.MAX_VALUE)) : state.focusContext.reset(world, worldSettings, grid, RECHECK_STEP_BUDGET, Long.MAX_VALUE);
        List<CellPos> revealed = null;
        try {
            for (int i = 0; i < count && ctx.steps > 0; i++) {
                long key = changes[i];
                int x = CellPos.unpackX(key);
                int y = CellPos.unpackY(key);
                int z = CellPos.unpackZ(key);
                int cellX = Math.floorDiv(x, size);
                int cellY = Math.floorDiv(y, size);
                int cellZ = Math.floorDiv(z, size);
                if (y < ctx.minY || y >= ctx.maxY || state.isCellVisible(cellX, cellY, cellZ, size)) {
                    continue;
                }
                double dx = x + 0.5 - ex;
                double dy = y + 0.5 - ey;
                double dz = z + 0.5 - ez;
                if (dx * dx + dy * dy + dz * dz > RECHECK_DISTANCE_SQ) {
                    continue;
                }
                Object chunk = ctx.slotChunk[ctx.slot(x >> 4, z >> 4)];
                if (chunk == null) {
                    continue;
                }
                int allowed = ctx.occludes(chunk, x, y, z) ? depthLimit - 1 : depthLimit;
                if (allowed < 0 || !ctx.sees(ex, ey, ez, x + 0.5, y + 0.5, z + 0.5, allowed)) {
                    continue;
                }
                CellPos cell = new CellPos(cellX, cellY, cellZ, size);
                state.markCellVisible(cell);
                if (revealed == null) {
                    revealed = new ArrayList<>();
                }
                revealed.add(cell);
            }
        } finally {
            ctx.release();
        }
        if (revealed != null) {
            sendCellChanges(player, state, world, worldSettings, revealed, true);
        }
    }

    // Whether this viewer's client has the block's real state right now: an exempt viewer, a world without terrain masking, a block
    // outside the masked range or above its column's cutoffs, or one in an earned cell. The same judgement the block-change mask
    // makes; safe on any thread (raw chunk reads only).
    public boolean isBlockVisible(Player viewer, int x, int y, int z) {
        PlayerState state = states.get(viewer.getUniqueId());
        if (state == null || state.bypassed()) {
            // Nothing is masked for a viewer the engine does not handle or that is exempt.
            return true;
        }
        World world = state.world();
        if (world == null) {
            world = viewer.getWorld();
        }
        WorldSettings worldSettings = config.worldSettings(world);
        if (!worldSettings.terrainMaskingEnabled() || y < world.getMinHeight() || y >= worldSettings.maskCeilingY() || state.isBlockVisible(x, y, z, config.blockGrid().size())) {
            return true;
        }
        // Below the soil cutoff every block is fake; between it and the hard cutoff only valuable ones are (an unreadable one counts as valuable).
        Object chunk = NmsBlockReader.chunkAt(world, x >> 4, z >> 4);
        Object block = chunk == null ? null : NmsBlockReader.stateAt(chunk, x & 15, y, z & 15);
        return !masksUnearnedChange(state, world, x, y, z, block, liveCeilings(world, worldSettings, x, z), false);
    }

    // Runs a task on the thread that owns this player: at once when called there, otherwise on that thread's next turn. The API's
    // writes go through here, so a call from any thread is safe.
    public void runForPlayer(Player player, Runnable task) {
        if (Scheduling.owns(player)) {
            task.run();
        } else if (plugin.isEnabled()) {
            Scheduling.runFor(plugin, player, task);
        }
    }

    // Whether this entity id is currently withheld from the viewer.
    public boolean isEntityIdHidden(Player viewer, int entityId) {
        PlayerState state = states.get(viewer.getUniqueId());
        return state != null && state.isEntityHidden(entityId);
    }

    // Cached bypass state; thread-safe.
    public boolean isBypassedCached(Player player) {
        PlayerState state = states.get(player.getUniqueId());
        return state != null && state.bypassed();
    }

    // Reveals the cell containing this block right away, e.g. after the player edits it.
    public void forceRevealBlock(Player player, int x, int y, int z) {
        PlayerState state = states.get(player.getUniqueId());
        if (state == null || state.bypassed()) {
            return;
        }
        // The block change alters occlusion even in an earned cell: the verdicts whose sight line runs past it are traced again.
        state.noteOcclusionChange(x, y, z);
        // The new opening may show terrain no ray has reached yet: let an idle player's refinement passes run once more.
        state.restartRefinement();
        World world = player.getWorld();
        WorldSettings worldSettings = config.worldSettings(world);
        if (!worldSettings.terrainMaskingEnabled()) {
            return;
        }
        CellPos cell = CellPos.of(x, y, z, config.blockGrid().size());
        if (state.isCellVisible(cell)) {
            return;
        }
        state.markCellVisible(cell);
        sendCellChanges(player, state, world, worldSettings, List.of(cell), true);
    }

    // Reveals the player's surroundings immediately, used on join, teleport and respawn before the next scheduled scan.
    private void immediateBubbleReveal(Player player, PlayerState state, WorldSettings worldSettings, World world, double eyeX, double eyeY, double eyeZ) {
        immediateBubbleReveal(player, state, worldSettings, world, eyeX, eyeY, eyeZ, false);
    }

    private void immediateBubbleReveal(Player player, PlayerState state, WorldSettings worldSettings, World world, double eyeX, double eyeY, double eyeZ, boolean saveForReset) {
        if (!worldSettings.terrainMaskingEnabled() || state.bypassed()) {
            return;
        }
        LongIntMap touched = new LongIntMap(32);
        try {
            addBubble(world, worldSettings, eyeX, eyeY, eyeZ, touched);
        } catch (RuntimeException exception) {
            plugin.getLogger().log(Level.FINE, "Immediate bubble reveal skipped for " + player.getName(), exception);
            return;
        }
        if (saveForReset && !touched.isEmpty()) {
            int gridSize = config.blockGrid().size();
            long[] keys = new long[touched.size()];
            int[] index = {0};
            touched.forEach((key, depth) -> keys[index[0]++] = key);
            state.noteRespawnBubble(world.getUID(), gridSize, keys);
        }
        state.bubbleMoved(BlockRay.floor(eyeX), BlockRay.floor(eyeY), BlockRay.floor(eyeZ));
        revealAll(player, state, world, worldSettings, touched, Integer.MAX_VALUE);
    }

    // Cheap pass along the view direction: five rays that reveal what the player looks at right away.
    private void revealFocusCells(Player player, PlayerState state, WorldSettings worldSettings, World world, Location eye) {
        GridSettings.BlockGrid scanSettings = config.blockGrid();
        int depthLimit = config.entityGrid().occlusionBlocks();
        RayContext ctx = state.focusContext == null ? (state.focusContext = new RayContext(world, worldSettings, scanSettings, FOCUS_STEP_BUDGET, Long.MAX_VALUE)) : state.focusContext.reset(world, worldSettings, scanSettings, FOCUS_STEP_BUDGET, Long.MAX_VALUE);
        try {
            LongIntMap touched = state.focusTouched;
            touched.clear();

            double ex = eye.getX();
            double ey = eye.getY();
            double ez = eye.getZ();
            int focusDistance = effectiveScanRadius(player, world) * 16;
            for (int[] offset : FOCUS_RAY_OFFSETS) {
                double yaw = Math.toRadians(eye.getYaw()) + Math.toRadians(offset[0]);
                double pitch = Math.toRadians(eye.getPitch()) + Math.toRadians(offset[1]);
                double cosPitch = Math.cos(pitch);
                double dx = -Math.sin(yaw) * cosPitch;
                double dy = -Math.sin(pitch);
                double dz = Math.cos(yaw) * cosPitch;
                traceRay(ctx, ex, ey, ez, dx, dy, dz, viewRayLength(dx, dz, focusDistance), touched);
                if (ctx.steps <= 0) {
                    break;
                }
            }

            // The player's surroundings must stay real, or nearby mobs get hidden inside fake stone.
            if (state.bubbleMoved(eye.getBlockX(), eye.getBlockY(), eye.getBlockZ())) {
                addBubble(world, worldSettings, ex, ey, ez, touched);
            }
            revealAll(player, state, world, worldSettings, touched, depthLimit);
        } finally {
            ctx.release();
        }
    }

    // Marks every unearned cell of the map within the depth limit as earned and sends it.
    private void revealAll(Player player, PlayerState state, World world, WorldSettings worldSettings, LongIntMap touched, int depthLimit) {
        if (touched.isEmpty()) {
            return;
        }
        int gridSize = config.blockGrid().size();
        List<CellPos> revealed = new ArrayList<>();
        touched.forEach((key, depth) -> {
            if (depth > depthLimit) {
                // The ray reached this cell through too many solid blocks to be visible.
                return;
            }
            CellPos cell = new CellPos(CellPos.unpackX(key), CellPos.unpackY(key), CellPos.unpackZ(key), gridSize);
            if (!state.isCellVisible(cell)) {
                state.markCellVisible(cell);
                revealed.add(cell);
            }
        });
        sendCellChanges(player, state, world, worldSettings, revealed, true);
    }

    private void refreshVisibleCells(Player player, PlayerState state, WorldSettings worldSettings, World world, Location eye) {
        GridSettings.BlockGrid scanSettings = config.blockGrid();
        // Checked before the scan is claimed, so a player over the shared budget just scans on a later tick.
        long available = terrainBudget.available(scanSettings.maxScanMicrosPerTick() * 1_000L);
        if (available < MIN_SCAN_NANOS) {
            return;
        }
        if (!state.shouldRefreshScan(world.getName(), eye.getX(), eye.getY(), eye.getZ(), eye.getYaw(), eye.getPitch(), scanSettings, REFINE_OFFSETS.length - 1)) {
            return;
        }
        long started = System.nanoTime();
        try {
            runTerrainScan(player, state, worldSettings, world, eye, scanSettings, Math.min(scanSettings.maxScanMicros() * 1_000L, available));
        } finally {
            terrainBudget.spend(System.nanoTime() - started);
        }
    }

    private void runTerrainScan(Player player, PlayerState state, WorldSettings worldSettings, World world, Location eye, GridSettings.BlockGrid scanSettings, long budgetNanos) {
        int scanRadiusChunks = effectiveScanRadius(player, world);
        int centerChunkX = eye.getBlockX() >> 4;
        int centerChunkZ = eye.getBlockZ() >> 4;

        // Forget anything outside render distance to keep memory bounded. Nothing is sent: the player cannot see it from here.
        state.forgetOutside(centerChunkX, centerChunkZ, scanRadiusChunks);

        int maxDistanceBlocks = scanRadiusChunks * 16;
        RayPlan plan = rayPlan(scanSettings.size(), maxDistanceBlocks);
        long now = System.nanoTime();
        long deadline = now + budgetNanos;
        // The rays get 70% of the scan; the rest is kept for filling open air, so the fill never pushes a scan over its budget.
        boolean fill = fillsOpenAir(scanSettings);
        long raysDeadline = fill ? now + budgetNanos * 7 / 10 : deadline;
        int raySteps = fill ? scanSettings.maxStepsPerScan() * 7 / 10 : scanSettings.maxStepsPerScan();
        RayContext ctx = state.scanContext == null ? (state.scanContext = new RayContext(world, worldSettings, scanSettings, raySteps, raysDeadline)) : state.scanContext.reset(world, worldSettings, scanSettings, raySteps, raysDeadline);
        try {
            LongIntMap touched = state.scanTouched;
            touched.clear();

            double ex = eye.getX();
            double ey = eye.getY();
            double ez = eye.getZ();

            // Cast in slices: a scan that runs out stops, and the next one carries on from the next ray.
            int count = plan.count();
            int start = state.rayCursor() % count;
            boolean idle = state.refinePass() > 0;
            // A pass that is already complete is not cast again: the scan only runs on for deferred reveals or for the frontier.
            int toCast = Math.max(0, count - state.rayProgress());
            if (toCast == 0 && !idle && !state.lastScanStill()) {
                // A moving player whose scan only ran on for deferred reveals: start the next pass. A player standing still whose scan
                // only runs on for the fill casts nothing more (the idle passes come after it), or the scans would never end.
                state.restartPass();
                toCast = count;
            }
            boolean newPass = state.rayProgress() == 0 && toCast > 0;
            double frontierDistance = frontierDistance(scanSettings.size(), plan);
            if (idle) {
                ctx.setView(ex, ey, ez, eye.getYaw(), eye.getPitch());
                ctx.seedState = state;
                ctx.seedDistance = frontierDistance;
            }
            double[] offset = REFINE_OFFSETS[Math.min(state.refinePass(), REFINE_OFFSETS.length - 1)];
            if (!idle && plan.frontCount() > 0) {
                // A moving player: what is on the screen first. The front cone continues from its own cursor with up to 60% of the rays'
                // time, so the view ahead is swept every scan instead of once per full pass around the player.
                long frontDeadline = now + (raysDeadline - now) * 6 / 10;
                ctx.deadline = frontDeadline;
                int frontCast = castRays(ctx, plan, ex, ey, ez, eye.getYaw(), eye.getPitch(), offset, state.frontCursor(), plan.frontCount(), plan.frontCount(), maxDistanceBlocks, touched);
                state.advanceFrontCursor(frontCast, plan.frontCount());
                ctx.deadline = raysDeadline;
                ctx.timeUp = false;
            }
            int cast = castPattern(ctx, plan, ex, ey, ez, eye.getYaw(), eye.getPitch(), offset, start, toCast, maxDistanceBlocks, touched);
            boolean patternComplete = state.rayProgress() + cast >= count;
            state.advanceRays(cast, count);
            state.setPassComplete(patternComplete);
            ctx.seedState = null;

            boolean frontierLeft = idle && growFrontier(state, ctx, touched, ex, ey, ez, maxDistanceBlocks, frontierDistance);
            if (fill) {
                // The fill's share: the rest of the time and steps (whatever the rays left unused carries over too).
                ctx.deadline = deadline;
                ctx.timeUp = false;
                ctx.steps = Math.max(0, ctx.steps) + scanSettings.maxStepsPerScan() - raySteps;
            }
            boolean revealBudgetLeft = revealCells(player, state, world, worldSettings, eye, touched, ctx, maxDistanceBlocks, newPass);
            state.setPendingDeferredReveals(!patternComplete || revealBudgetLeft || frontierLeft);
        } finally {
            ctx.release();
        }
    }

    // Cells further away than this are wider than half the gap between two neighbouring rays.
    static double frontierDistance(int gridSize, RayPlan plan) {
        return gridSize / (2.0 * Math.max(plan.yawStep(), plan.pitchStep()));
    }

    // Casts up to toCast rays of the pattern, starting at ray start, rotated onto the look direction.
    int castPattern(RayContext ctx, RayPlan plan, double ex, double ey, double ez, float yawDegrees, float pitchDegrees, double[] offset, int start, int toCast, int maxDistance, LongIntMap touched) {
        return castRays(ctx, plan, ex, ey, ez, yawDegrees, pitchDegrees, offset, start, toCast, plan.count(), maxDistance, touched);
    }

    // The longest a view ray may run. The client draws every block of the chunks within its view distance, however far up or down,
    // so a ray ends where it is that far away sideways; one going steeply up or down ends at the mask ceiling or the world's floor
    // instead (traceRay stops there), long before the cap. A sphere of the view distance left the bottom of a deep shaft or ravine
    // fake although the client drew it.
    static int viewRayLength(double dx, double dz, int radiusBlocks) {
        double sideways = Math.sqrt(dx * dx + dz * dz);
        return sideways * MAX_VIEW_RAY_BLOCKS <= radiusBlocks ? MAX_VIEW_RAY_BLOCKS : (int) Math.ceil(radiusBlocks / sideways);
    }

    // The world is at most 4064 blocks high; no ray needs to run further than that.
    private static final int MAX_VIEW_RAY_BLOCKS = 4096;

    // Casts up to toCast rays from ray start on, wrapping at wrapAt (the whole pattern, or just its front part).
    int castRays(RayContext ctx, RayPlan plan, double ex, double ey, double ez, float yawDegrees, float pitchDegrees, double[] offset, int start, int toCast, int wrapAt, int maxDistance, LongIntMap touched) {
        double pitch = Math.toRadians(pitchDegrees) + offset[1] * plan.pitchStep();
        double cosPitch = Math.cos(pitch);
        double sinPitch = Math.sin(pitch);
        double yaw = Math.toRadians(yawDegrees) + offset[0] * plan.yawStep();
        double cosYaw = Math.cos(yaw);
        double sinYaw = Math.sin(yaw);
        int cast = 0;
        while (cast < toCast) {
            if (ctx.exhausted()) {
                break;
            }
            int index = start + cast;
            if (index >= wrapAt) {
                index %= wrapAt;
            }
            double dx = plan.xs()[index];
            double dy = plan.ys()[index];
            double dz = plan.zs()[index];
            double pitchedY = dy * cosPitch - dz * sinPitch;
            double pitchedZ = dz * cosPitch + dy * sinPitch;
            double rx = dx * cosYaw - pitchedZ * sinYaw;
            double rz = pitchedZ * cosYaw + dx * sinYaw;
            traceRay(ctx, ex, ey, ez, rx, pitchedY, rz, viewRayLength(rx, rz, maxDistance), touched);
            cast++;
        }
        return cast;
    }

    // Face and edge neighbours of a cell; edges carry the growth round wall corners.
    private static final int[][] FRONTIER_NEIGHBOURS = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}, {1, 1, 0}, {1, -1, 0}, {-1, 1, 0}, {-1, -1, 0}, {1, 0, 1}, {1, 0, -1}, {-1, 0, 1}, {-1, 0, -1}, {0, 1, 1}, {0, 1, -1}, {0, -1, 1}, {0, -1, -1}};

    // Frontier growth for an idle player: test the neighbours of far reached cells with rays aimed straight at them.
    boolean growFrontier(PlayerState state, RayContext ctx, LongIntMap touched, double ex, double ey, double ez, int maxDistance, double minDistance) {
        int gridSize = ctx.gridSize;
        int depthLimit = config.entityGrid().occlusionBlocks();
        // Smaller cells mean more of them on the same surface: the budget grows with their number, from 8192 rays for 8-block cells up to 32768.
        state.ensureFrontierBudget(Math.max(8_192, Math.min(32_768, 8_192 * 64 / (gridSize * gridSize))));
        while (state.hasFrontier()) {
            if (ctx.exhausted()) {
                return true;
            }
            long key = state.pollFrontier();
            int cellX = CellPos.unpackX(key);
            int cellY = CellPos.unpackY(key);
            int cellZ = CellPos.unpackZ(key);
            for (int[] offset : FRONTIER_NEIGHBOURS) {
                int nx = cellX + offset[0];
                int ny = cellY + offset[1];
                int nz = cellZ + offset[2];
                long neighbour = CellPos.pack(nx, ny, nz);
                if (!state.markFrontierSeen(neighbour)) {
                    continue;
                }
                double half = gridSize / 2.0;
                double cx = nx * gridSize + half - ex;
                double cy = ny * gridSize + half - ey;
                double cz = nz * gridSize + half - ez;
                double distance = Math.sqrt(cx * cx + cy * cy + cz * cz);
                double priority = ctx.frontierPriority(nx, ny, nz);
                // The view distance bounds what the client draws sideways only (see viewRayLength).
                if (distance < minDistance || cx * cx + cz * cz > (double) maxDistance * maxDistance || Double.isNaN(priority) || !holdsHiddenTerrain(ctx, nx, ny, nz)) {
                    continue;
                }
                if (touched.get(neighbour, Integer.MAX_VALUE) <= depthLimit || state.isCellVisible(nx, ny, nz, gridSize) || reachCell(state, ctx, touched, ex, ey, ez, nx, ny, nz, depthLimit, neighbour)) {
                    state.enqueueFrontier(neighbour, priority);
                } else if (ctx.exhausted()) {
                    // The budget ran out part-way through this cell's rays: test it again later.
                    state.forgetFrontierSeen(neighbour);
                }
                if (ctx.exhausted()) {
                    // Finish this cell's remaining neighbours on the next scan.
                    state.enqueueFrontier(key, ctx.frontierPriority(cellX, cellY, cellZ));
                    return true;
                }
            }
        }
        return false;
    }

    // Whether a cell lies where something is masked: below the ceiling and below the highest masked block of a loaded chunk it overlaps.
    private static boolean holdsHiddenTerrain(RayContext ctx, int cellX, int cellY, int cellZ) {
        int gridSize = ctx.gridSize;
        int minY = cellY * gridSize;
        if (minY >= ctx.maskCeilingY || minY + gridSize <= ctx.minY) {
            return false;
        }
        int minX = cellX * gridSize;
        int minZ = cellZ * gridSize;
        for (int chunkX = minX >> 4; chunkX <= (minX + gridSize - 1) >> 4; chunkX++) {
            for (int chunkZ = minZ >> 4; chunkZ <= (minZ + gridSize - 1) >> 4; chunkZ++) {
                int slot = ctx.slot(chunkX, chunkZ);
                if (ctx.slotChunk[slot] != null && ctx.slotTop[slot] > minY) {
                    return true;
                }
            }
        }
        return false;
    }

    // Aims at each cell face that looks towards the eye: its nearest point first, then four points across it.
    private boolean reachCell(PlayerState state, RayContext ctx, LongIntMap touched, double ex, double ey, double ez, int cellX, int cellY, int cellZ, int depthLimit, long cellKey) {
        int gridSize = ctx.gridSize;
        // The context's scratch vectors: this runs for every cell the frontier aims at.
        double[] min = ctx.reachMin;
        min[0] = cellX * gridSize;
        min[1] = cellY * gridSize;
        min[2] = cellZ * gridSize;
        double[] eye = ctx.reachEye;
        eye[0] = ex;
        eye[1] = ey;
        eye[2] = ez;
        double[] point = ctx.reachPoint;
        double[] direction = ctx.reachDirection;
        for (int axis = 0; axis < 3; axis++) {
            double plane;
            if (eye[axis] < min[axis]) {
                plane = min[axis] + 0.01;
            } else if (eye[axis] > min[axis] + gridSize) {
                plane = min[axis] + gridSize - 0.01;
            } else {
                // The eye is level with this pair of faces: neither looks towards it.
                continue;
            }
            int u = (axis + 1) % 3;
            int v = (axis + 2) % 3;
            for (int sample = 0; sample < 5; sample++) {
                point[axis] = plane;
                if (sample == 0) {
                    double inset = Math.min(0.5, gridSize / 4.0);
                    point[u] = Math.max(min[u] + inset, Math.min(min[u] + gridSize - inset, eye[u]));
                    point[v] = Math.max(min[v] + inset, Math.min(min[v] + gridSize - inset, eye[v]));
                } else {
                    point[u] = min[u] + gridSize * (((sample - 1) & 1) + 0.5) / 2.0;
                    point[v] = min[v] + gridSize * (((sample - 1) >> 1) + 0.5) / 2.0;
                }
                if (!state.takeFrontierRay()) {
                    return false;
                }
                double dx = point[0] - ex;
                double dy = point[1] - ey;
                double dz = point[2] - ez;
                double length = Math.sqrt(dx * dx + dy * dy + dz * dz);
                if (length < 1.0e-6) {
                    continue;
                }
                dx /= length;
                dy /= length;
                dz /= length;
                // Follow the ray through the whole cell: its face may hang in open air, with the solid part deeper.
                double exit = Double.MAX_VALUE;
                direction[0] = dx;
                direction[1] = dy;
                direction[2] = dz;
                for (int a = 0; a < 3; a++) {
                    if (direction[a] > 1.0e-12) {
                        exit = Math.min(exit, (min[a] + gridSize - eye[a]) / direction[a]);
                    } else if (direction[a] < -1.0e-12) {
                        exit = Math.min(exit, (min[a] - eye[a]) / direction[a]);
                    }
                }
                double reach = Math.max(length, exit == Double.MAX_VALUE ? length : exit);
                traceRay(ctx, ex, ey, ez, dx, dy, dz, (int) Math.ceil(reach) + 1, touched);
                if (touched.get(cellKey, Integer.MAX_VALUE) <= depthLimit) {
                    return true;
                }
                if (ctx.exhausted()) {
                    return false;
                }
            }
        }
        return reachExposedFaces(state, ctx, touched, ex, ey, ez, cellX, cellY, cellZ, depthLimit, cellKey);
    }

    // How many exposed block faces of one cell are aimed at, at most.
    private static final int EXPOSED_FACE_SAMPLES = 16;

    // Second try: aim at the cell's exposed block faces, for surfaces that run through the cell (caves, ledges).
    private boolean reachExposedFaces(PlayerState state, RayContext ctx, LongIntMap touched, double ex, double ey, double ez, int cellX, int cellY, int cellZ, int depthLimit, long cellKey) {
        int gridSize = ctx.gridSize;
        int minX = cellX * gridSize;
        int minY = Math.max(ctx.minY, cellY * gridSize);
        int minZ = cellZ * gridSize;
        int maxY = Math.min(ctx.maxY, cellY * gridSize + gridSize);
        ctx.steps -= gridSize * gridSize * gridSize;
        // Kept on the context and reused for every cell of the scan.
        long[] faces = ctx.faceBuffer;
        if (faces == null) {
            faces = ctx.faceBuffer = new long[64];
        }
        int found = 0;
        for (int x = minX; x < minX + gridSize; x++) {
            for (int z = minZ; z < minZ + gridSize; z++) {
                int slot = ctx.slot(x >> 4, z >> 4);
                Object chunk = ctx.slotChunk[slot];
                int top = Math.min(maxY, ctx.slotTop[slot]);
                if (chunk == null) {
                    continue;
                }
                for (int y = minY; y < top; y++) {
                    if (!ctx.occludes(chunk, x, y, z)) {
                        continue;
                    }
                    for (int axis = 0; axis < 3; axis++) {
                        int side;
                        double eyeAt = axis == 0 ? ex : (axis == 1 ? ey : ez);
                        int voxelAt = axis == 0 ? x : (axis == 1 ? y : z);
                        if (eyeAt < voxelAt) {
                            side = -1;
                        } else if (eyeAt > voxelAt + 1) {
                            side = 1;
                        } else {
                            continue;
                        }
                        int nx = x + (axis == 0 ? side : 0);
                        int ny = y + (axis == 1 ? side : 0);
                        int nz = z + (axis == 2 ? side : 0);
                        if (ny >= ctx.minY && ny < ctx.maxY) {
                            int neighbourSlot = ctx.slot(nx >> 4, nz >> 4);
                            Object neighbourChunk = ctx.slotChunk[neighbourSlot];
                            if (neighbourChunk == null || ctx.occludes(neighbourChunk, nx, ny, nz)) {
                                continue;
                            }
                        }
                        if (found == faces.length) {
                            faces = Arrays.copyOf(faces, found * 2);
                            ctx.faceBuffer = faces;
                        }
                        // The block's offsets inside the cell (16 bits each), the axis and the side.
                        faces[found++] = ((long) (x - minX) << 40) | ((long) (z - minZ) << 24) | ((long) (y - minY) << 8) | ((long) axis << 1) | (side > 0 ? 1L : 0L);
                    }
                }
            }
        }
        if (found == 0) {
            return false;
        }
        int stride = Math.max(1, found / EXPOSED_FACE_SAMPLES);
        for (int i = stride / 2; i < found; i += stride) {
            if (!state.takeFrontierRay() || ctx.exhausted()) {
                return false;
            }
            long face = faces[i];
            int x = minX + (int) (face >>> 40);
            int z = minZ + (int) ((face >>> 24) & 0xFFFF);
            int y = minY + (int) ((face >>> 8) & 0xFFFF);
            int axis = (int) ((face >>> 1) & 3);
            boolean positive = (face & 1L) != 0;
            // The centre of that block face, a hair inside the block.
            double px = x + 0.5;
            double py = y + 0.5;
            double pz = z + 0.5;
            double inside = positive ? 0.99 : 0.01;
            if (axis == 0) {
                px = x + inside;
            } else if (axis == 1) {
                py = y + inside;
            } else {
                pz = z + inside;
            }
            double dx = px - ex;
            double dy = py - ey;
            double dz = pz - ez;
            double length = Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (length < 1.0e-6) {
                continue;
            }
            traceRay(ctx, ex, ey, ez, dx / length, dy / length, dz / length, (int) Math.ceil(length) + 1, touched);
            if (touched.get(cellKey, Integer.MAX_VALUE) <= depthLimit) {
                return true;
            }
        }
        return false;
    }

    // Reveals cells reached through at most grids.entities.occlusion-blocks; near cells first.
    private boolean revealCells(Player player, PlayerState state, World world, WorldSettings worldSettings, Location eye, LongIntMap touched, RayContext ctx, int maxDistance, boolean newPass) {
        GridSettings.BlockGrid scanSettings = config.blockGrid();
        int gridSize = scanSettings.size();
        int cellCost = gridSize * gridSize * gridSize;
        long blockBudget = Math.max(scanSettings.maxRevealedBlocksPerScan(), cellCost);
        int depthLimit = config.entityGrid().occlusionBlocks();

        boolean fill = fillsOpenAir(scanSettings);
        // Cells already real that a ray reached again are looked at by the fill only once the eye has moved since the last such
        // look: a player standing still would otherwise queue the same cells scan after scan, and the scans would never stop.
        boolean reoffer = fill && state.reofferDue(newPass);
        // Cells already carried over once are not carried again: only what this scan's rays found may wait for the next scan.
        List<CellPos> carried = state.takeDeferredCells();
        LongIntMap carriedOnce = state.carriedCells;
        carriedOnce.clear();
        for (int i = 0, size = carried.size(); i < size; i++) {
            CellPos cell = carried.get(i);
            carriedOnce.put(CellPos.pack(cell.cellX(), cell.cellY(), cell.cellZ()), 0);
        }
        // The carried list is no longer the state's: it becomes this scan's list of found cells.
        List<CellPos> found = carried.isEmpty() ? new ArrayList<>() : carried;
        touched.forEach((key, depth) -> {
            if (depth <= depthLimit) {
                int cellX = CellPos.unpackX(key);
                int cellY = CellPos.unpackY(key);
                int cellZ = CellPos.unpackZ(key);
                if (!state.isCellVisible(cellX, cellY, cellZ, gridSize)) {
                    // An object only for a cell that is about to be revealed.
                    found.add(new CellPos(cellX, cellY, cellZ, gridSize));
                } else if (reoffer) {
                    // A cell already real that a ray reached again: from where the player is now its neighbours may be in view
                    // although they were not from where it was revealed, so the fill looks at them again (queued by key, no object).
                    state.offerAirFill(key, gridSize);
                }
            }
        });
        if (fill && !state.hasAirFill()) {
            // Cells the fill could not see from an earlier spot get another look from here.
            state.takeFillRetries(gridSize);
        }
        if (found.isEmpty() && !(fill && state.hasAirFill())) {
            return false;
        }
        // The fill keeps a quarter of the blocks for itself: while flying the rays find more than one scan may send, and without its
        // own share the fill would wait until the player stops, leaving single cubes in the air all the way.
        long fillShare = fill ? Math.max(cellCost, blockBudget / 4) : 0;
        long rayBudget = Math.max(cellCost, blockBudget - fillShare);
        blockBudget -= rayBudget;
        List<CellPos> candidates = found;
        List<CellPos> ordered = candidates;
        if ((long) candidates.size() * cellCost > rayBudget) {
            // Nearest cells first.
            double ex = eye.getX();
            double ey = eye.getY();
            double ez = eye.getZ();
            int count = candidates.size();
            long[] keys = new long[count];
            for (int i = 0; i < count; i++) {
                float distance = (float) distanceSquared(candidates.get(i), ex, ey, ez, gridSize);
                keys[i] = ((long) Float.floatToIntBits(distance) << 32) | i;
            }
            Arrays.sort(keys);
            ordered = new ArrayList<>(count);
            for (long key : keys) {
                ordered.add(candidates.get((int) key));
            }
        }

        List<CellPos> revealed = new ArrayList<>();
        List<CellPos> leftover = null;
        for (int i = 0; i < ordered.size(); i++) {
            CellPos cell = ordered.get(i);
            if (state.isCellVisible(cell)) {
                continue;
            }
            if (rayBudget - cellCost < 0) {
                // Cap the work per pass; the rest found by this scan's rays waits for the next scan (once).
                leftover = new ArrayList<>();
                for (int j = i; j < ordered.size() && leftover.size() < MAX_DEFERRED_CELLS; j++) {
                    CellPos rest = ordered.get(j);
                    if (carriedOnce.get(CellPos.pack(rest.cellX(), rest.cellY(), rest.cellZ()), -1) < 0) {
                        leftover.add(rest);
                    }
                }
                break;
            }
            rayBudget -= cellCost;
            state.markCellVisible(cell);
            revealed.add(cell);
            if (fill) {
                state.offerAirFill(cell);
            }
        }
        // Whatever the rays left unused goes to the fill as well.
        blockBudget += rayBudget;
        if (fill && blockBudget >= cellCost) {
            // The gaps the rays left in open air close from the cells just revealed (and from earlier ones still queued).
            fillOpenAir(state, ctx, eye.getX(), eye.getY(), eye.getZ(), maxDistance, (int) (blockBudget / cellCost), revealed);
        }
        sendCellChanges(player, state, world, worldSettings, revealed, true);
        if (leftover != null) {
            state.setDeferredCells(leftover);
            return true;
        }
        return fill && (state.hasAirFill() || state.fillRetryDue());
    }

    // Why the cell holding this block is real or fake for a player, as one line (the /raytrace why command). Runs on the player's thread.
    public void explainCell(Player player, int blockX, int blockY, int blockZ, java.util.function.Consumer<String> out) {
        Scheduling.runFor(plugin, player, () -> {
            PlayerState state = states.get(player.getUniqueId());
            World world = player.getWorld();
            if (state == null) {
                out.accept("no state for " + player.getName());
                return;
            }
            WorldSettings worldSettings = config.worldSettings(world);
            GridSettings.BlockGrid grid = config.blockGrid();
            int size = grid.size();
            int cellX = Math.floorDiv(blockX, size);
            int cellY = Math.floorDiv(blockY, size);
            int cellZ = Math.floorDiv(blockZ, size);
            Location eye = player.getEyeLocation();
            double ex = eye.getX();
            double ey = eye.getY();
            double ez = eye.getZ();
            if (Math.abs(blockX - ex) > 512 || Math.abs(blockY - ey) > 512 || Math.abs(blockZ - ez) > 512) {
                // Sight lines are walked block by block: a block far away would stall the server's thread.
                out.accept("that block is more than 512 blocks from " + player.getName());
                return;
            }
            RayContext ctx = new RayContext(world, worldSettings, grid, 2_000_000, System.nanoTime() + 50_000_000L);
            StringBuilder line = new StringBuilder();
            line.append("cell ").append(cellX).append(',').append(cellY).append(',').append(cellZ);
            line.append(" real=").append(state.isCellVisible(cellX, cellY, cellZ, size));
            line.append(" hiddenTerrain=").append(holdsHiddenTerrain(ctx, cellX, cellY, cellZ));
            line.append(" allAir=").append(ctx.isOpenAir(cellX, cellY, cellZ));
            double cx = cellX * size + size / 2.0;
            double cy = cellY * size + size / 2.0;
            double cz = cellZ * size + size / 2.0;
            line.append(String.format(java.util.Locale.ROOT, " dist=%.1f", Math.sqrt((cx - ex) * (cx - ex) + (cy - ey) * (cy - ey) + (cz - ez) * (cz - ez))));
            line.append(" centreSeen=").append(ctx.sees(ex, ey, ez, cx, cy, cz));
            line.append(" fillQueue=").append(state.hasAirFill()).append(" retryDue=").append(state.fillRetryDue());
            line.append(" neighbours[");
            for (int[] offset : FACE_NEIGHBOURS) {
                int fx = cellX - offset[0];
                int fy = cellY - offset[1];
                int fz = cellZ - offset[2];
                // The neighbour on that side, and whether the fill could reveal this cell from it right now.
                line.append(state.isCellVisible(fx, fy, fz, size) ? 'R' : 'f').append(ctx.isOpenAir(fx, fy, fz) ? 'a' : 'm');
                line.append(seesSharedFace(ctx, ex, ey, ez, cellX, cellY, cellZ, offset, true, 0) ? '+' : '-').append(' ');
            }
            line.append(']');
            // The column's cutoffs: the chunk packet masks below maskTop, a reveal sends real blocks below revealTop.
            int column = ((blockX & 15) << 4) | (blockZ & 15);
            CeilingEntry packetEntry = ceilingCache.get(new CeilingKey(world.getUID(), blockX >> 4, blockZ >> 4));
            CeilingEntry point = pointEntry(world, worldSettings, blockX >> 4, blockZ >> 4);
            line.append(" chunkLoaded=").append(NmsBlockReader.chunkAt(world, blockX >> 4, blockZ >> 4) != null);
            line.append(" packetMask=").append(packetEntry == null ? "-" : packetEntry.ceilings()[column] + "/" + packetEntry.oreCeilings()[column]);
            line.append(" revealTop=").append(hardCeiling(world, worldSettings, point, blockX, blockZ));
            out.accept(line.toString());
        });
    }

    // The largest cell the open-air fill works with: bigger cells are few and wide, and the rays alone close them.
    static final int MAX_FILL_CELL_SIZE = 8;

    // Whether the open-air fill runs: for cells no bigger than 8x8x8. A 9-block cell or more would not even fit a chunk evenly.
    static boolean fillsOpenAir(GridSettings.BlockGrid grid) {
        return grid.size() <= MAX_FILL_CELL_SIZE;
    }

    // Where on a face the fill aims: its middle, then (allQuarters) the middles of its four quarters.
    private static final double[][] FACE_SAMPLES = {{0.5, 0.5}, {0.25, 0.25}, {0.75, 0.25}, {0.25, 0.75}, {0.75, 0.75}};

    // Whether the eye sees the face of cell (nx, ny, nz) that the offset points back across: a hair inside the cell, so the block
    // aimed at is the one on that face, and the line reaches it from the open side or not at all.
    private static boolean seesSharedFace(RayContext ctx, double ex, double ey, double ez, int nx, int ny, int nz, int[] offset, boolean allQuarters, int allowed) {
        int gridSize = ctx.gridSize;
        int axis = offset[0] != 0 ? 0 : (offset[1] != 0 ? 1 : 2);
        int cellOnAxis = axis == 0 ? nx : (axis == 1 ? ny : nz);
        double plane = offset[axis] > 0 ? cellOnAxis * gridSize + 0.01 : (cellOnAxis + 1) * gridSize - 0.01;
        int u = (axis + 1) % 3;
        int v = (axis + 2) % 3;
        double baseU = (u == 0 ? nx : (u == 1 ? ny : nz)) * (double) gridSize;
        double baseV = (v == 0 ? nx : (v == 1 ? ny : nz)) * (double) gridSize;
        int samples = allQuarters ? FACE_SAMPLES.length : 1;
        for (int i = 0; i < samples; i++) {
            double pu = baseU + FACE_SAMPLES[i][0] * gridSize;
            double pv = baseV + FACE_SAMPLES[i][1] * gridSize;
            double px = axis == 0 ? plane : (u == 0 ? pu : pv);
            double py = axis == 1 ? plane : (u == 1 ? pu : pv);
            double pz = axis == 2 ? plane : (u == 2 ? pu : pv);
            if (ctx.sees(ex, ey, ez, px, py, pz, allowed)) {
                return true;
            }
        }
        return false;
    }

    // How many open spots of a shared face are aimed at, at most.
    private static final int OPENING_SAMPLES = 16;

    // Whether the eye sees the face of cell (nx, ny, nz) that the offset points back across, where the revealed cell (fromX, fromY,
    // fromZ) is open on its side of it: a sliver of the neighbour seen through a gap in a ledge, past a pillar or over lava, which none
    // of the fixed face points catches (it shows up as a small fake cube until the crosshair is put on it). Every block of the
    // revealed side of the face is read; each open one is a spot to aim at, a hair inside the neighbour. A face with nothing open on
    // the revealed side - rock against rock - costs the reads and no sight line.
    private static boolean seesThroughOpening(RayContext ctx, double ex, double ey, double ez, int fromX, int fromY, int fromZ, int[] offset) {
        int gridSize = ctx.gridSize;
        int axis = offset[0] != 0 ? 0 : (offset[1] != 0 ? 1 : 2);
        int fromOnAxis = axis == 0 ? fromX : (axis == 1 ? fromY : fromZ);
        // The face between the two cells, and the layer of blocks of the revealed cell along it.
        int plane = offset[axis] > 0 ? (fromOnAxis + 1) * gridSize : fromOnAxis * gridSize;
        int layer = offset[axis] > 0 ? plane - 1 : plane;
        double eyeOnAxis = axis == 0 ? ex : (axis == 1 ? ey : ez);
        // The eye must be on the revealed cell's side of the face, or the face looks away from it.
        if (offset[axis] > 0 ? eyeOnAxis >= plane : eyeOnAxis <= plane) {
            return false;
        }
        if (axis == 1 && (layer < ctx.minY || layer >= ctx.maxY)) {
            return false;
        }
        int u = (axis + 1) % 3;
        int v = (axis + 2) % 3;
        int baseU = (u == 0 ? fromX : (u == 1 ? fromY : fromZ)) * gridSize;
        int baseV = (v == 0 ? fromX : (v == 1 ? fromY : fromZ)) * gridSize;
        ctx.steps -= gridSize * gridSize;
        // The open spots as offsets on the face (u * gridSize + v), kept on the context and reused for every face of the scan.
        int[] open = ctx.openingBuffer;
        if (open == null || open.length < gridSize * gridSize) {
            open = ctx.openingBuffer = new int[gridSize * gridSize];
        }
        int found = 0;
        for (int du = 0; du < gridSize; du++) {
            for (int dv = 0; dv < gridSize; dv++) {
                int x = axis == 0 ? layer : (u == 0 ? baseU + du : baseV + dv);
                int y = axis == 1 ? layer : (u == 1 ? baseU + du : baseV + dv);
                int z = axis == 2 ? layer : (u == 2 ? baseU + du : baseV + dv);
                if (y < ctx.minY || y >= ctx.maxY) {
                    continue;
                }
                Object chunk = ctx.slotChunk[ctx.slot(x >> 4, z >> 4)];
                if (chunk != null && !ctx.occludes(chunk, x, y, z)) {
                    open[found++] = du * gridSize + dv;
                }
            }
        }
        if (found == 0) {
            return false;
        }
        double target = offset[axis] > 0 ? plane + 0.01 : plane - 0.01;
        int stride = Math.max(1, found / OPENING_SAMPLES);
        for (int i = stride / 2; i < found; i += stride) {
            if (ctx.exhausted()) {
                return false;
            }
            double pu = baseU + open[i] / gridSize + 0.5;
            double pv = baseV + open[i] % gridSize + 0.5;
            double px = axis == 0 ? target : (u == 0 ? pu : pv);
            double py = axis == 1 ? target : (u == 1 ? pu : pv);
            double pz = axis == 2 ? target : (u == 2 ? pu : pv);
            if (ctx.sees(ex, ey, ez, px, py, pz, 0)) {
                return true;
            }
        }
        return false;
    }

    private static final int[][] FACE_NEIGHBOURS = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};

    // Spreads from revealed cells through open air: a hidden face neighbour that holds nothing but air and whose centre the eye sees
    // (through at most the occlusion grace, like every ray) turns real as well and spreads further; a neighbour that is not all air
    // turns real when the eye sees the face it shows the revealed cell on a clear line, and spreads further the same way. This closes
    // the single fake cubes the rays miss between them in caverns; rock behind what is in sight, ores in it and anything not in sight
    // stay as they are. Bounded by the scan's time,
    // steps and block budget; whatever is left continues on the next scan.
    void fillOpenAir(PlayerState state, RayContext ctx, double ex, double ey, double ez, int maxDistance, int maxCells, List<CellPos> into) {
        int gridSize = ctx.gridSize;
        int added = 0;
        double maxDistanceSq = (double) maxDistance * maxDistance;
        while (added < maxCells && state.hasAirFill()) {
            if (ctx.exhausted()) {
                return;
            }
            long from = state.pollAirFill();
            int fromX = CellPos.unpackX(from);
            int fromY = CellPos.unpackY(from);
            int fromZ = CellPos.unpackZ(from);
            // Whether the cell it spreads from is all air (0 not read yet, 1 yes, -1 no).
            int fromOpen = 0;
            for (int[] offset : FACE_NEIGHBOURS) {
                int nx = fromX + offset[0];
                int ny = fromY + offset[1];
                int nz = fromZ + offset[2];
                if (state.isCellVisible(nx, ny, nz, gridSize) || !holdsHiddenTerrain(ctx, nx, ny, nz)) {
                    continue;
                }
                double cx = nx * gridSize + gridSize / 2.0;
                double cy = ny * gridSize + gridSize / 2.0;
                double cz = nz * gridSize + gridSize / 2.0;
                double dx = cx - ex;
                double dy = cy - ey;
                double dz = cz - ez;
                // Cheapest test first: the distance, then the cell's blocks, then the sight line.
                // Sideways only, as the client draws whole chunk columns (see viewRayLength).
                if (dx * dx + dz * dz > maxDistanceSq) {
                    continue;
                }
                boolean open = ctx.isOpenAir(nx, ny, nz);
                if (open) {
                    // All air: its centre (with the occlusion grace, like a ray), or else the middle of the face it shares with the
                    // open cell on a clear line (a ledge can hide the centre while the rest of the cell is in plain view).
                    if (!ctx.sees(ex, ey, ez, cx, cy, cz) && !seesSharedFace(ctx, ex, ey, ez, nx, ny, nz, offset, false, 0)) {
                        // Out of sight from here only: looked at again once the eye has moved.
                        state.addFillRetry(from);
                        continue;
                    }
                } else {
                    // Not all air (a spike tip, a ledge, lava): it turns real when the eye sees the face it shows the revealed cell -
                    // its middle or a quarter point, or else a spot where the revealed cell is open against it (a gap, a notch) - on a
                    // clear line: no grace through thin walls, and the line reaches that face only
                    // through air, so a cell behind rock never opens this way. Chains of such cells (a rough nether roof, spike after
                    // spike) close one after another, which rays alone leave as single cubes.
                    if (!seesSharedFace(ctx, ex, ey, ez, nx, ny, nz, offset, true, 0) && !seesThroughOpening(ctx, ex, ey, ez, fromX, fromY, fromZ, offset)) {
                        if (fromOpen == 0) {
                            fromOpen = ctx.isOpenAir(fromX, fromY, fromZ) ? 1 : -1;
                        }
                        // Worth another look from elsewhere only next to open air; behind rock it stays hidden from everywhere near.
                        if (fromOpen > 0) {
                            state.addFillRetry(from);
                        }
                        continue;
                    }
                }
                CellPos neighbour = new CellPos(nx, ny, nz, gridSize);
                state.markCellVisible(neighbour);
                into.add(neighbour);
                state.offerAirFill(CellPos.pack(nx, ny, nz), gridSize);
                added++;
                if (ctx.exhausted() || added >= maxCells) {
                    // Its other neighbours are looked at on the next scan.
                    state.requeueAirFill(from, gridSize);
                    return;
                }
            }
        }
    }

    private static double distanceSquared(CellPos cell, double ex, double ey, double ez, int gridSize) {
        double dx = (cell.minBlockX() + gridSize / 2.0) - ex;
        double dy = (cell.minBlockY() + gridSize / 2.0) - ey;
        double dz = (cell.minBlockZ() + gridSize / 2.0) - ez;
        return dx * dx + dy * dy + dz * dz;
    }

    // Server and client view distance (whichever is smaller), plus grids.blocks.extra-view-chunks, clamped to ABSOLUTE_MAX_RADIUS_CHUNKS.
    private int effectiveScanRadius(Player player, World world) {
        int serverViewDistance = world.getViewDistance();
        int clientViewDistance;
        try {
            clientViewDistance = player.getClientViewDistance();
        } catch (Throwable throwable) {
            // Not available on every server version; the server's view distance is a fine substitute.
            clientViewDistance = serverViewDistance;
        }
        int radius = Math.min(serverViewDistance, clientViewDistance) + config.blockGrid().extraViewChunks();
        return Math.max(2, Math.min(radius, ABSOLUTE_MAX_RADIUS_CHUNKS));
    }

    // Everything one scan needs: a per-scan chunk cache, direct block reads and the scan's step and time budget.
    // A player keeps one for its scans and one for its look-direction pass, reset before each use (tick thread only), so neither
    // allocates its chunk cache again every scan or every tick.
    final class RayContext {
        World world;
        int minY;
        int maxY;
        int maskCeilingY;
        int gridSize;
        int grace;
        boolean direct;
        Object chunkSource;
        UUID worldId;
        long deadline;
        int steps;
        boolean timeUp;
        // Idle passes only: rays that meet terrain at least seedDistance away in the view cone seed the frontier.
        PlayerState seedState;
        double seedDistance = Double.MAX_VALUE;
        // Eye and unit look direction for the frontier's view cone and ordering.
        double viewX;
        double viewY;
        double viewZ;
        double lookX;
        double lookY;
        double lookZ;

        void setView(double eyeX, double eyeY, double eyeZ, float yawDegrees, float pitchDegrees) {
            viewX = eyeX;
            viewY = eyeY;
            viewZ = eyeZ;
            double yaw = Math.toRadians(yawDegrees);
            double pitch = Math.toRadians(pitchDegrees);
            lookX = -Math.sin(yaw) * Math.cos(pitch);
            lookY = -Math.sin(pitch);
            lookZ = Math.cos(yaw) * Math.cos(pitch);
        }

        // Frontier priority: minus the cosine of the angle from the crosshair, or NaN outside the view cone.
        double frontierPriority(int cellX, int cellY, int cellZ) {
            double half = gridSize / 2.0;
            double dx = cellX * gridSize + half - viewX;
            double dy = cellY * gridSize + half - viewY;
            double dz = cellZ * gridSize + half - viewZ;
            double length = Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (length < 1.0e-6) {
                return -1.0;
            }
            double cos = (dx * lookX + dy * lookY + dz * lookZ) / length;
            return cos < FRONTIER_VIEW_CONE_COS ? Double.NaN : -cos;
        }

        private static final int SLOTS = 128;
        private final long[] slotKey = new long[SLOTS];
        private final boolean[] slotUsed = new boolean[SLOTS];
        private final Object[] slotChunk = new Object[SLOTS];
        private final int[] slotTop = new int[SLOTS];

        WorldSettings worldSettings;
        // The exposed faces of the cell the frontier aims at, reused for every cell of the scan.
        long[] faceBuffer;
        // The open spots of a face the fill aims at, reused for every face of the scan.
        int[] openingBuffer;
        // reachCell's vectors (cell corner, eye, aim point, direction), reused for every cell of the scan.
        final double[] reachMin = new double[3];
        final double[] reachEye = new double[3];
        final double[] reachPoint = new double[3];
        final double[] reachDirection = new double[3];

        RayContext(World world, WorldSettings worldSettings, GridSettings.BlockGrid grid, int stepBudget, long deadline) {
            reset(world, worldSettings, grid, stepBudget, deadline);
        }

        // Ready for a new scan: settings and budget as given, an empty chunk cache (nothing from the last scan carries over).
        RayContext reset(World world, WorldSettings worldSettings, GridSettings.BlockGrid grid, int stepBudget, long deadline) {
            this.world = world;
            this.worldSettings = worldSettings;
            this.minY = world.getMinHeight();
            this.maxY = world.getMaxHeight();
            this.maskCeilingY = worldSettings.maskCeilingY();
            this.gridSize = grid.size();
            this.grace = grid.occlusionGraceBlocks();
            this.chunkSource = NmsBlockReader.chunkSource(world);
            this.direct = chunkSource != null;
            this.worldId = world.getUID();
            this.deadline = deadline;
            this.steps = stepBudget;
            this.timeUp = false;
            this.seedState = null;
            this.seedDistance = Double.MAX_VALUE;
            release();
            return this;
        }

        // Empties the chunk cache: a kept context must not hold chunks the server has unloaded since (a player standing still
        // for minutes runs no scan that would replace them).
        void release() {
            Arrays.fill(slotUsed, false);
            Arrays.fill(slotChunk, null);
            seedState = null;
        }

        boolean exhausted() {
            if (steps <= 0 || timeUp) {
                return true;
            }
            if (deadline != Long.MAX_VALUE && System.nanoTime() > deadline) {
                timeUp = true;
                return true;
            }
            return false;
        }

        // The slot holding this chunk, loading it into the per-scan cache on first use.
        int slot(int chunkX, int chunkZ) {
            long key = chunkKey(chunkX, chunkZ);
            int slot = (int) ((key * 0x9E3779B97F4A7C15L) >>> 57);
            if (slotUsed[slot] && slotKey[slot] == key) {
                return slot;
            }
            Object chunk;
            if (testTerrain != null) {
                chunk = Boolean.TRUE;
            } else if (direct) {
                chunk = NmsBlockReader.chunkAt(chunkSource, chunkX, chunkZ);
            } else if (!Scheduling.ownsChunk(world, chunkX, chunkZ)) {
                // Another region's chunk (Folia) cannot be read here: like an unloaded one, rays stop and nothing in it is earned.
                chunk = null;
            } else {
                chunk = world.isChunkLoaded(chunkX, chunkZ) ? world.getChunkAt(chunkX, chunkZ) : null;
            }
            slotUsed[slot] = true;
            slotKey[slot] = key;
            slotChunk[slot] = chunk;
            // Cells above the highest masked block of a chunk hold no hidden terrain, so rays do not record them. The bound comes from the
            // short-lived ceiling entry (re-read from the live height map every few seconds), not the long-kept one: ground raised since
            // (a filled-in pit, a build) is masked at once, so the scan must be allowed to reveal it at once too.
            CeilingEntry entry = chunk != null && testTerrain == null ? pointEntry(world, worldSettings, chunkX, chunkZ) : null;
            int bound = entry != null ? entry.maxHard() : peekMaxHard(worldId, chunkX, chunkZ);
            if (chunk != null && testTerrain == null && bound != Integer.MAX_VALUE) {
                SentTops tops = sentTops(worldId, chunkX, chunkZ);
                if (tops != null && tops.highMax > bound) {
                    bound = tops.highMax;
                }
            }
            slotTop[slot] = Math.min(maskCeilingY, bound);
            return slot;
        }

        boolean occludes(Object chunk, int x, int y, int z) {
            if (testTerrain != null) {
                return testTerrain.solid(x, y, z);
            }
            if (direct) {
                return NmsBlockReader.isOccluding(chunk, x & 15, y, z & 15);
            }
            return ((Chunk) chunk).getBlock(x & 15, y, z & 15).getType().isOccluding();
        }

        boolean isAir(Object chunk, int x, int y, int z) {
            if (testTerrain != null) {
                return !testTerrain.solid(x, y, z);
            }
            if (direct) {
                return NmsBlockReader.isAirState(NmsBlockReader.stateAt(chunk, x & 15, y, z & 15));
            }
            return ((Chunk) chunk).getBlock(x & 15, y, z & 15).getType().isAir();
        }

        // Whether every block of the cell is air; an unloaded chunk counts as not. Each block read costs a step.
        boolean isOpenAir(int cellX, int cellY, int cellZ) {
            int minX = cellX * gridSize;
            int minZ = cellZ * gridSize;
            int fromY = Math.max(cellY * gridSize, minY);
            int toY = Math.min(cellY * gridSize + gridSize, maxY);
            if (fromY >= toY) {
                return false;
            }
            if (direct && 16 % gridSize == 0) {
                // A cell this size lies inside one section. In a cavern most sections are nothing but air, which the server
                // already counts: one call answers for the whole cell instead of reading its blocks.
                Object chunk = slotChunk[slot(minX >> 4, minZ >> 4)];
                if (chunk == null) {
                    return false;
                }
                steps--;
                if (NmsBlockReader.sectionHasOnlyAir(chunk, fromY)) {
                    return true;
                }
            }
            steps -= gridSize * gridSize * gridSize;
            for (int x = minX; x < minX + gridSize; x++) {
                for (int z = minZ; z < minZ + gridSize; z++) {
                    Object chunk = slotChunk[slot(x >> 4, z >> 4)];
                    if (chunk == null) {
                        return false;
                    }
                    for (int y = fromY; y < toY; y++) {
                        if (!isAir(chunk, x, y, z)) {
                            return false;
                        }
                    }
                }
            }
            return true;
        }

        // Whether the eye sees a point: at most the occlusion grace in solid blocks on the line, the point's own block not counted.
        // An unloaded chunk on the way blocks the view.
        boolean sees(double ex, double ey, double ez, double tx, double ty, double tz) {
            return sees(ex, ey, ez, tx, ty, tz, grace);
        }

        // The same with its own allowance of solid blocks on the line (0: a clear line of sight).
        boolean sees(double ex, double ey, double ez, double tx, double ty, double tz, int allowed) {
            double dx = tx - ex;
            double dy = ty - ey;
            double dz = tz - ez;
            double length = Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (length < 1.0e-6) {
                return true;
            }
            dx /= length;
            dy /= length;
            dz /= length;
            int x = BlockRay.floor(ex);
            int y = BlockRay.floor(ey);
            int z = BlockRay.floor(ez);
            int targetX = BlockRay.floor(tx);
            int targetY = BlockRay.floor(ty);
            int targetZ = BlockRay.floor(tz);
            int stepX = dx > 0 ? 1 : (dx < 0 ? -1 : 0);
            int stepY = dy > 0 ? 1 : (dy < 0 ? -1 : 0);
            int stepZ = dz > 0 ? 1 : (dz < 0 ? -1 : 0);
            double tDeltaX = stepX == 0 ? Double.MAX_VALUE : Math.abs(1.0 / dx);
            double tDeltaY = stepY == 0 ? Double.MAX_VALUE : Math.abs(1.0 / dy);
            double tDeltaZ = stepZ == 0 ? Double.MAX_VALUE : Math.abs(1.0 / dz);
            double tMaxX = stepX > 0 ? (x + 1 - ex) / dx : (stepX < 0 ? (ex - x) / -dx : Double.MAX_VALUE);
            double tMaxY = stepY > 0 ? (y + 1 - ey) / dy : (stepY < 0 ? (ey - y) / -dy : Double.MAX_VALUE);
            double tMaxZ = stepZ > 0 ? (z + 1 - ez) / dz : (stepZ < 0 ? (ez - z) / -dz : Double.MAX_VALUE);
            int solids = 0;
            boolean first = true;
            // The section last looked at and whether it is nothing but air (then its blocks are not read).
            long sectionKey = Long.MIN_VALUE;
            boolean sectionAir = false;
            Object chunk = null;
            while (true) {
                if (x == targetX && y == targetY && z == targetZ) {
                    return true;
                }
                if (!first && y >= minY && y < maxY) {
                    long key = CellPos.pack(x >> 4, y >> 4, z >> 4);
                    if (key != sectionKey) {
                        sectionKey = key;
                        chunk = slotChunk[slot(x >> 4, z >> 4)];
                        sectionAir = direct && chunk != null && NmsBlockReader.sectionHasOnlyAir(chunk, y);
                    }
                    if (chunk == null || (!sectionAir && occludes(chunk, x, y, z) && ++solids > allowed)) {
                        return false;
                    }
                }
                first = false;
                if (--steps <= 0) {
                    return false;
                }
                double t;
                if (tMaxX <= tMaxY && tMaxX <= tMaxZ) {
                    x += stepX;
                    t = tMaxX;
                    tMaxX += tDeltaX;
                } else if (tMaxY <= tMaxZ) {
                    y += stepY;
                    t = tMaxY;
                    tMaxY += tDeltaY;
                } else {
                    z += stepZ;
                    t = tMaxZ;
                    tMaxZ += tDeltaZ;
                }
                if (t > length + 1.0) {
                    // Numerically past the point without landing in its block: it lies right on an edge, which the walk saw.
                    return true;
                }
            }
        }

        // Self-check only: a made-up world, every chunk loaded, solid where this says so.
        TestTerrain testTerrain;
    }

    @FunctionalInterface
    interface TestTerrain {
        boolean solid(int x, int y, int z);
    }

    // 3D DDA through cells below the flat mask ceiling.
    void traceRay(RayContext ctx, double ex, double ey, double ez, double dx, double dy, double dz, int maxDistanceBlocks, LongIntMap touched) {
        int minY = ctx.minY;
        int maxY = ctx.maxY;
        int maskCeilingY = ctx.maskCeilingY;
        int gridSize = ctx.gridSize;
        int grace = ctx.grace;

        if (ey >= maskCeilingY && dy >= 0.0) {
            // Above the protected range and not descending - cannot reach masked terrain.
            return;
        }

        int x = BlockRay.floor(ex);
        int y = BlockRay.floor(ey);
        int z = BlockRay.floor(ez);

        int stepX = BlockRay.signum(dx);
        int stepY = BlockRay.signum(dy);
        int stepZ = BlockRay.signum(dz);

        double tDeltaX = stepX == 0 ? Double.MAX_VALUE : Math.abs(1.0 / dx);
        double tDeltaY = stepY == 0 ? Double.MAX_VALUE : Math.abs(1.0 / dy);
        double tDeltaZ = stepZ == 0 ? Double.MAX_VALUE : Math.abs(1.0 / dz);

        // Axis-aligned rays must get Double.MAX_VALUE, not NaN from a division by zero.
        double tMaxX = stepX > 0 ? (x + 1 - ex) / dx : (stepX < 0 ? (ex - x) / -dx : Double.MAX_VALUE);
        double tMaxY = stepY > 0 ? (y + 1 - ey) / dy : (stepY < 0 ? (ey - y) / -dy : Double.MAX_VALUE);
        double tMaxZ = stepZ > 0 ? (z + 1 - ez) / dz : (stepZ < 0 ? (ez - z) / -dz : Double.MAX_VALUE);

        int depth = 0;
        boolean firstVoxel = true;

        int chunkX = Integer.MIN_VALUE;
        int chunkZ = Integer.MIN_VALUE;
        int slot;
        Object chunk = null;
        int chunkTop = maskCeilingY;
        double t = 0.0;
        // The section the ray is in and whether it is nothing but air: such a section needs no block reads at all.
        boolean sectionCheck = ctx.direct;
        int sectionY = Integer.MIN_VALUE;
        boolean sectionAir = false;
        // The cell last recorded and its depth: the blocks of one cell come in a row, so the map is written once per cell, not per block.
        long lastCell = Long.MIN_VALUE;
        int lastDepth = Integer.MAX_VALUE;

        while (true) {
            if (y >= minY && y < maxY) {
                int cx = x >> 4;
                int cz = z >> 4;
                if (cx != chunkX || cz != chunkZ) {
                    chunkX = cx;
                    chunkZ = cz;
                    slot = ctx.slot(cx, cz);
                    chunk = ctx.slotChunk[slot];
                    chunkTop = ctx.slotTop[slot];
                    if (chunk == null) {
                        // Outside loaded chunks - the client cannot see beyond them anyway.
                        return;
                    }
                    sectionY = Integer.MIN_VALUE;
                }
                if (sectionCheck && (y >> 4) != sectionY) {
                    sectionY = y >> 4;
                    sectionAir = NmsBlockReader.sectionHasOnlyAir(chunk, y);
                }
                boolean occluding = false;
                if (!firstVoxel && !sectionAir) {
                    occluding = ctx.occludes(chunk, x, y, z);
                    if (occluding) {
                        depth++;
                    }
                }
                if (y < chunkTop) {
                    int cellX = Math.floorDiv(x, gridSize);
                    int cellY = Math.floorDiv(y, gridSize);
                    int cellZ = Math.floorDiv(z, gridSize);
                    long cellKey = CellPos.pack(cellX, cellY, cellZ);
                    if (cellKey != lastCell || depth < lastDepth) {
                        touched.putMin(cellKey, depth);
                        lastCell = cellKey;
                        lastDepth = depth;
                    }
                    if (occluding && depth == 1 && ctx.seedState != null && t >= ctx.seedDistance) {
                        // The first surface this ray met, far enough away that neighbouring cells may lie between two pattern rays.
                        double priority = ctx.frontierPriority(cellX, cellY, cellZ);
                        if (!Double.isNaN(priority)) {
                            ctx.seedState.offerFrontierSeed(cellKey, priority);
                        }
                    }
                }
                if (occluding && depth > grace) {
                    // Too many solid blocks: stop.
                    return;
                }
            }
            firstVoxel = false;

            if (--ctx.steps <= 0) {
                return;
            }
            if ((ctx.steps & 1023) == 0 && ctx.deadline != Long.MAX_VALUE && System.nanoTime() > ctx.deadline) {
                ctx.timeUp = true;
                return;
            }

            if (tMaxX <= tMaxY && tMaxX <= tMaxZ) {
                x += stepX;
                t = tMaxX;
                tMaxX += tDeltaX;
            } else if (tMaxY <= tMaxZ) {
                y += stepY;
                t = tMaxY;
                tMaxY += tDeltaY;
            } else {
                z += stepZ;
                t = tMaxZ;
                tMaxZ += tDeltaZ;
            }

            if (t > maxDistanceBlocks) {
                return;
            }
            if (y < minY) {
                // Below the world floor - nothing left to see.
                return;
            }
            if (y >= maskCeilingY && dy >= 0.0) {
                // Rose above the protected range.
                return;
            }
        }
    }

    // Marks the player's immediate surroundings as visible, so the ground under their feet never desyncs.
    private void addBubble(World world, WorldSettings worldSettings, double eyeX, double eyeY, double eyeZ, LongIntMap touched) {
        int minY = world.getMinHeight();
        int maskCeilingY = worldSettings.maskCeilingY();
        int gridSize = config.blockGrid().size();
        int centerX = BlockRay.floor(eyeX);
        int centerY = BlockRay.floor(eyeY);
        int centerZ = BlockRay.floor(eyeZ);
        int lowY = Math.max(minY, centerY - BUBBLE_DOWN_BLOCKS);
        int highY = Math.min(maskCeilingY - 1, centerY + BUBBLE_UP_BLOCKS);
        if (lowY > highY) {
            return;
        }
        // Walk the cells the box overlaps (at most a few), not its blocks.
        for (int cellX = Math.floorDiv(centerX - BUBBLE_HORIZONTAL_BLOCKS, gridSize); cellX <= Math.floorDiv(centerX + BUBBLE_HORIZONTAL_BLOCKS, gridSize); cellX++) {
            for (int cellY = Math.floorDiv(lowY, gridSize); cellY <= Math.floorDiv(highY, gridSize); cellY++) {
                for (int cellZ = Math.floorDiv(centerZ - BUBBLE_HORIZONTAL_BLOCKS, gridSize); cellZ <= Math.floorDiv(centerZ + BUBBLE_HORIZONTAL_BLOCKS, gridSize); cellZ++) {
                    touched.putMin(CellPos.pack(cellX, cellY, cellZ), 0);
                }
            }
        }
    }

    // A growing list of block changes inside one 16x16x16 section.
    private static final class SectionChanges {
        final int sectionX;
        final int sectionY;
        final int sectionZ;
        short[] positions = new short[64];
        Object[] states = new Object[64];
        int count;

        SectionChanges(int sectionX, int sectionY, int sectionZ) {
            this.sectionX = sectionX;
            this.sectionY = sectionY;
            this.sectionZ = sectionZ;
        }

        void add(int x, int y, int z, Object state) {
            if (count == positions.length) {
                positions = Arrays.copyOf(positions, count * 2);
                states = Arrays.copyOf(states, count * 2);
            }
            // The server packs a section-relative position as (x << 8) | (z << 4) | y.
            positions[count] = (short) (((x & 15) << 8) | ((z & 15) << 4) | (y & 15));
            states[count] = state;
            count++;
        }
    }

    // The cells ordered by chunk column, then section, then position, so neighbours come one after another.
    static List<CellPos> bySection(List<CellPos> cells) {
        if (cells.size() < 2) {
            return cells;
        }
        List<CellPos> ordered = new ArrayList<>(cells);
        ordered.sort(SECTION_ORDER);
        return ordered;
    }

    private static final java.util.Comparator<CellPos> SECTION_ORDER = (a, b) -> {
        int c = Integer.compare(a.minBlockX() >> 4, b.minBlockX() >> 4);
        if (c == 0) {
            c = Integer.compare(a.minBlockZ() >> 4, b.minBlockZ() >> 4);
        }
        if (c == 0) {
            c = Integer.compare(a.minBlockY() >> 4, b.minBlockY() >> 4);
        }
        if (c == 0) {
            c = Integer.compare(a.minBlockY(), b.minBlockY());
        }
        if (c == 0) {
            c = Integer.compare(a.minBlockX(), b.minBlockX());
        }
        return c != 0 ? c : Integer.compare(a.minBlockZ(), b.minBlockZ());
    };

    // Sends the real blocks of these cells (reveal, cells already earned) or their fake blocks (hide).
    private void sendCellChanges(Player player, PlayerState state, World world, WorldSettings worldSettings, List<CellPos> cells, boolean reveal) {
        if (cells.isEmpty()) {
            return;
        }
        if (!directBlockChangesBroken && NmsBlockReader.available() && state.channel() != null) {
            try {
                if (sendCellChangesDirect(state, world, worldSettings, cells, reveal)) {
                    return;
                }
            } catch (Throwable throwable) {
                directBlockChangesBroken = true;
                if (loggedDirectBlockFailure.compareAndSet(false, true)) {
                    plugin.getLogger().log(Level.WARNING, "Raytrace could not send terrain changes straight from server block states; falling back to the slower Bukkit path.", throwable);
                }
            }
        }
        sendCellChangesBukkit(player, world, worldSettings, cells, reveal);
    }

    // Builds section packets straight from server block states; blocks equal to the fake block are skipped.
    private boolean sendCellChangesDirect(PlayerState state, World world, WorldSettings worldSettings, List<CellPos> cells, boolean reveal) {
        Object source = NmsBlockReader.chunkSource(world);
        if (source == null) {
            return false;
        }
        int minY = world.getMinHeight();
        Map<Long, SectionChanges> sections = new HashMap<>();
        // Neighbouring cells are handled together: sorted by section, a run of them shares one chunk lookup, one ceiling
        // entry and one section entry, and each block costs only its own read (no lookup or boxing per block).
        List<CellPos> ordered = bySection(cells);
        // The fake block per Y, filled as it is needed; one array for the whole batch.
        Object[] fakeStates = new Object[world.getMaxHeight() - minY];
        int lastChunkX = Integer.MIN_VALUE;
        int lastChunkZ = Integer.MIN_VALUE;
        Object chunk = null;
        CeilingEntry entry = null;
        SentTops tops = null;
        long currentKey = Long.MIN_VALUE;
        SectionChanges current = null;
        long[] blockEntities = null;
        int blockEntityCount = 0;
        UUID worldId = world.getUID();

        for (CellPos cell : ordered) {
            int baseX = cell.minBlockX();
            int baseY = cell.minBlockY();
            int baseZ = cell.minBlockZ();
            int size = cell.size();
            for (int x = baseX; x < baseX + size; x++) {
                for (int z = baseZ; z < baseZ + size; z++) {
                    int chunkX = x >> 4;
                    int chunkZ = z >> 4;
                    if (chunkX != lastChunkX || chunkZ != lastChunkZ) {
                        lastChunkX = chunkX;
                        lastChunkZ = chunkZ;
                        // Never load or generate a chunk here; the chunk mask fills it in when sent.
                        chunk = NmsBlockReader.chunkAt(source, chunkX, chunkZ);
                        entry = chunk == null ? null : pointEntry(world, worldSettings, chunkX, chunkZ);
                        tops = chunk == null || !reveal ? null : sentTops(worldId, chunkX, chunkZ);
                    }
                    if (chunk == null) {
                        continue;
                    }
                    int column = ((x & 15) << 4) | (z & 15);
                    int ceiling = hardCeiling(world, worldSettings, entry, x, z);
                    int top = tops == null ? ceiling : Math.max(ceiling, Math.min(tops.highHard[column], world.getMaxHeight()));
                    int soil = reveal || entry == null ? ceiling : Math.min(ceiling, entry.ceilings()[column]);
                    if (top <= minY) {
                        continue;
                    }
                    int fromY = Math.max(baseY, minY);
                    int toY = Math.min(baseY + size, top);
                    for (int y = fromY; y < toY; y++) {
                        Object fake = fakeStates[y - minY];
                        if (fake == null) {
                            fake = fakeBlockStateFor(worldSettings, y);
                            if (fake == null) {
                                return false;
                            }
                            fakeStates[y - minY] = fake;
                        }
                        Object newState = fake;
                        if (reveal) {
                            newState = NmsBlockReader.stateAt(chunk, x & 15, y, z & 15);
                            if (newState == null) {
                                return false;
                            }
                            if (newState == fake && y < ceiling) {
                                // The client already shows exactly this block.
                                continue;
                            }
                            if (NmsBlockReader.hasBlockEntity(newState)) {
                                if (blockEntities == null) {
                                    blockEntities = new long[16];
                                } else if (blockEntityCount == blockEntities.length) {
                                    blockEntities = Arrays.copyOf(blockEntities, blockEntityCount * 2);
                                }
                                blockEntities[blockEntityCount++] = CellPos.pack(x, y, z);
                            }
                        } else if (y >= soil) {
                            Object real = NmsBlockReader.stateAt(chunk, x & 15, y, z & 15);
                            if (real == null) {
                                return false;
                            }
                            if (!NmsBlockReader.isSensitiveBlockState(real)) {
                                continue;
                            }
                        }
                        long key = CellPos.pack(x >> 4, y >> 4, z >> 4);
                        if (key != currentKey) {
                            // Only when the section changes: once per cell or run of cells, not once per block.
                            current = sections.get(key);
                            if (current == null) {
                                current = new SectionChanges(x >> 4, y >> 4, z >> 4);
                                sections.put(key, current);
                            }
                            currentKey = key;
                        }
                        current.add(x, y, z, newState);
                    }
                }
            }
        }

        List<Object> packets = new ArrayList<>(sections.size());
        for (SectionChanges section : sections.values()) {
            if (section.count == 0) {
                continue;
            }
            Object packet = NativeProtocol.newSectionBlocksUpdate(section.sectionX, section.sectionY, section.sectionZ, section.positions, section.states, section.count);
            if (packet == null) {
                return false;
            }
            packets.add(packet);
        }
        for (int i = 0; i < blockEntityCount; i++) {
            long position = blockEntities[i];
            int x = CellPos.unpackX(position);
            int y = CellPos.unpackY(position);
            int z = CellPos.unpackZ(position);
            if (!Scheduling.ownsChunk(world, x >> 4, z >> 4)) {
                continue;
            }
            Object update = NmsBlockReader.blockEntityUpdatePacket(NmsBlockReader.chunkAt(source, x >> 4, z >> 4), x, y, z);
            if (update != null) {
                packets.add(update);
            }
        }
        sendDirectBatch(state, packets);
        if (reveal) {
            resendLight(state, world, sections.values(), minY);
        }
        return true;
    }

    private final AtomicBoolean loggedLightResendFailure = new AtomicBoolean();

    // Terrain that turned real still carries the light its mask gave it on the client: none, so a lit cave or a dug-out shaft
    // would stay dark. The server's light of every section that changed follows the blocks, through this player's own packet
    // handler, which still clears it for every block the viewer sees as fake. A section that is dark on the server as well (most
    // of the underground) is already right on the client and is not sent.
    private void resendLight(PlayerState state, World world, Collection<SectionChanges> changed, int minY) {
        Object connection = state.connection();
        if (connection == null) {
            return;
        }
        Map<Long, java.util.BitSet> byChunk = null;
        int minSection = minY >> 4;
        for (SectionChanges section : changed) {
            if (section.count == 0 || !Scheduling.ownsChunk(world, section.sectionX, section.sectionZ)) {
                continue;
            }
            if (byChunk == null) {
                byChunk = new HashMap<>();
            }
            byChunk.computeIfAbsent(chunkKey(section.sectionX, section.sectionZ), ignored -> new java.util.BitSet())
                    .set(section.sectionY - minSection + NativeProtocol.LIGHT_SECTION_OFFSET);
        }
        if (byChunk == null) {
            return;
        }
        for (Map.Entry<Long, java.util.BitSet> entry : byChunk.entrySet()) {
            long key = entry.getKey();
            Object packet = NmsBlockReader.lightUpdatePacket(world, (int) (key >> 32), (int) key, entry.getValue());
            if (packet == null) {
                if (loggedLightResendFailure.compareAndSet(false, true)) {
                    plugin.getLogger().warning("Raytrace could not build a light update; terrain that turns real keeps the dark light of its mask until the server sends light there again. (Further occurrences are not logged.)");
                }
                return;
            }
            if (!NativeProtocol.carriesNoLight(packet)) {
                NativeProtocol.send(connection, packet);
            }
        }
    }

    // The Bukkit way: one multi-block change per chunk. Slower, but needs no server internals.
    private void sendCellChangesBukkit(Player player, World world, WorldSettings worldSettings, List<CellPos> cells, boolean reveal) {
        Map<ChunkXZ, List<BlockChanges.Change>> batch = new HashMap<>();
        int minY = world.getMinHeight();
        UUID worldId = world.getUID();
        for (CellPos cell : cells) {
            int baseX = cell.minBlockX();
            int baseY = cell.minBlockY();
            int baseZ = cell.minBlockZ();
            int size = cell.size();
            for (int x = baseX; x < baseX + size; x++) {
                int chunkX = x >> 4;
                for (int z = baseZ; z < baseZ + size; z++) {
                    int chunkZ = z >> 4;
                    int ceiling = hardCeiling(world, worldSettings, x, z);
                    SentTops tops = reveal ? sentTops(worldId, chunkX, chunkZ) : null;
                    int top = tops == null ? ceiling : Math.max(ceiling, Math.min(tops.highHard[((x & 15) << 4) | (z & 15)], world.getMaxHeight()));
                    if (top <= minY) {
                        continue;
                    }
                    boolean readable = Scheduling.ownsChunk(world, chunkX, chunkZ) && world.isChunkLoaded(chunkX, chunkZ);
                    // Never load or generate a chunk here; the chunk mask fills it in when sent. Another region's chunk (Folia) is not readable here and stays fake.
                    if (reveal && !readable) {
                        continue;
                    }
                    int soil = reveal || !readable ? ceiling : Math.min(ceiling, effectiveCeiling(world, worldSettings, x, z));
                    List<BlockChanges.Change> changes = batch.computeIfAbsent(new ChunkXZ(chunkX, chunkZ), ignored -> new ArrayList<>());
                    for (int y = baseY; y < baseY + size; y++) {
                        if (y < minY || y >= top) {
                            continue;
                        }
                        Material fake = worldSettings.fakeBlockFor(y);
                        if (fake == null) {
                            // No layers (masking switched off by a reload meanwhile): nothing is fake here.
                            continue;
                        }
                        if (reveal) {
                            Block block = world.getBlockAt(x, y, z);
                            if (block.getType() == fake && y < ceiling) {
                                continue;
                            }
                            changes.add(new BlockChanges.Change(x, y, z, block.getBlockData()));
                        } else {
                            if (y >= soil && !NmsBlockReader.isSensitiveMaterial(world.getBlockAt(x, y, z).getType())) {
                                continue;
                            }
                            changes.add(new BlockChanges.Change(x, y, z, fakeBlockData(fake)));
                        }
                    }
                }
            }
        }
        for (List<BlockChanges.Change> changes : batch.values()) {
            try {
                BlockChanges.send(player, world, changes);
            } catch (RuntimeException exception) {
                plugin.getLogger().log(Level.FINE, "Failed to send block-change batch to " + player.getName(), exception);
            }
        }
    }

    private BlockData fakeBlockData(Material material) {
        return fakeBlockDataCache.computeIfAbsent(material, Material::createBlockData);
    }

    // The cached canonical ray pattern for a ray count, built facing +Z and rotated at scan time.
    RayPlan rayPlan(int gridSize, int maxRadiusBlocks) {
        RayCounts counts = computeRayCounts(gridSize, maxRadiusBlocks);
        RayPlan cached = rayPlanCache.get(counts);
        if (cached != null) {
            return cached;
        }
        if (rayPlanCache.size() >= 64) {
            // Drop the cache instead of growing without bound; it rebuilds on demand.
            rayPlanCache.clear();
        }
        RayPlan plan = buildRayPlan(counts);
        rayPlanCache.put(counts, plan);
        return plan;
    }

    // Picks ray counts from grid size and view radius, then scales them to the total-ray budget.
    private RayCounts computeRayCounts(int gridSize, int maxRadiusBlocks) {
        double stepRadians = gridSize / (double) Math.max(1, maxRadiusBlocks);
        int front = raysForSpan(FRONT_SPAN_DEGREES, stepRadians);
        int side = raysForSpan(SIDE_SPAN_DEGREES, stepRadians);
        int back = raysForSpan(BACK_SPAN_DEGREES, stepRadians);
        int vertical = raysForSpan(VERTICAL_SPAN_DEGREES, stepRadians);

        long total = (front + side * 2L + back) * vertical;
        int target = config.blockGrid().targetTotalRays();
        if (total > target) {
            double scale = Math.sqrt(target / (double) total);
            front = scaleRayCount(front, scale);
            side = scaleRayCount(side, scale);
            back = scaleRayCount(back, scale);
            vertical = scaleRayCount(vertical, scale);
        }
        // Odd counts, so one ray always points exactly ahead and one exactly behind.
        return new RayCounts(toOdd(front), side, toOdd(back), toOdd(vertical));
    }

    private static int toOdd(int count) {
        return count % 2 == 0 ? count + 1 : count;
    }

    private static int raysForSpan(double spanDegrees, double stepRadians) {
        double spanRadians = Math.toRadians(spanDegrees);
        return Math.max(1, (int) Math.ceil(spanRadians / stepRadians) + 1);
    }

    private static int scaleRayCount(int count, double scale) {
        return Math.max(1, (int) Math.round(count * scale));
    }

    private static RayPlan buildRayPlan(RayCounts counts) {
        int horizontal = counts.front() + counts.side() * 2 + counts.back();
        int total = Math.max(1, horizontal * counts.vertical());
        float[] xs = new float[total];
        float[] ys = new float[total];
        float[] zs = new float[total];
        int index = 0;
        index = addDirections(xs, ys, zs, index, FRONT_MIN_YAW, FRONT_MAX_YAW, counts.front(), counts.vertical());
        index = addDirections(xs, ys, zs, index, SIDE_MIN_YAW, SIDE_MAX_YAW, counts.side(), counts.vertical());
        index = addDirections(xs, ys, zs, index, -SIDE_MAX_YAW, -SIDE_MIN_YAW, counts.side(), counts.vertical());
        index = addDirections(xs, ys, zs, index, BACK_MIN_YAW, BACK_MAX_YAW, counts.back(), counts.vertical());
        double yawStep = Math.toRadians(FRONT_SPAN_DEGREES) / Math.max(1, counts.front() - 1);
        double pitchStep = Math.toRadians(VERTICAL_SPAN_DEGREES) / Math.max(1, counts.vertical() - 1);
        interleave(xs, ys, zs, total);
        int frontCount = frontFirst(xs, ys, zs, total);
        return new RayPlan(total, xs, ys, zs, yawStep, pitchStep, frontCount);
    }

    // Reorders the rays so that any run of them is spread over every direction: a scan cut short by its time budget
    // (a player flying fast) then covers the whole view coarsely, instead of one sector fully and the rest not at all.
    private static void interleave(float[] xs, float[] ys, float[] zs, int count) {
        if (count < 3) {
            return;
        }
        // A golden-ratio step coprime with the count visits every ray once, in an evenly spread order.
        int stride = (int) Math.round(count * 0.6180339887);
        while (gcd(stride, count) != 1) {
            stride++;
        }
        float[] nx = new float[count];
        float[] ny = new float[count];
        float[] nz = new float[count];
        for (int i = 0, from = 0; i < count; i++, from = (from + stride) % count) {
            nx[i] = xs[from];
            ny[i] = ys[from];
            nz[i] = zs[from];
        }
        System.arraycopy(nx, 0, xs, 0, count);
        System.arraycopy(ny, 0, ys, 0, count);
        System.arraycopy(nz, 0, zs, 0, count);
    }

    // Moves the rays inside the front cone (facing +Z) to the start, keeping each part's interleaved order. Returns how many there are.
    private static int frontFirst(float[] xs, float[] ys, float[] zs, int count) {
        float limit = (float) Math.cos(Math.toRadians(FRONT_CONE_DEGREES));
        float[] nx = new float[count];
        float[] ny = new float[count];
        float[] nz = new float[count];
        int front = 0;
        for (int i = 0; i < count; i++) {
            if (zs[i] >= limit) {
                nx[front] = xs[i];
                ny[front] = ys[i];
                nz[front] = zs[i];
                front++;
            }
        }
        int next = front;
        for (int i = 0; i < count; i++) {
            if (zs[i] < limit) {
                nx[next] = xs[i];
                ny[next] = ys[i];
                nz[next] = zs[i];
                next++;
            }
        }
        System.arraycopy(nx, 0, xs, 0, count);
        System.arraycopy(ny, 0, ys, 0, count);
        System.arraycopy(nz, 0, zs, 0, count);
        return front;
    }

    private static int gcd(int a, int b) {
        while (b != 0) {
            int t = a % b;
            a = b;
            b = t;
        }
        return a;
    }

    private static int addDirections(float[] xs, float[] ys, float[] zs, int index, double minOffset, double maxOffset, int horizontalRays, int verticalRays) {
        if (horizontalRays <= 0 || verticalRays <= 0) {
            return index;
        }
        for (int h = 0; h < horizontalRays; h++) {
            double yawOffset = horizontalRays == 1 ? (minOffset + maxOffset) / 2.0 : minOffset + (maxOffset - minOffset) * h / (horizontalRays - 1);
            double rayYaw = Math.toRadians(yawOffset);
            double sin = Math.sin(rayYaw);
            double cos = Math.cos(rayYaw);
            for (int v = 0; v < verticalRays; v++) {
                double pitch = verticalRays == 1 ? 0.0 : Math.toRadians(VERTICAL_MIN_PITCH + VERTICAL_SPAN_DEGREES * v / (verticalRays - 1));
                double horizontalLength = Math.cos(pitch);
                xs[index] = (float) (-sin * horizontalLength);
                ys[index] = (float) (-Math.sin(pitch));
                zs[index] = (float) (cos * horizontalLength);
                index++;
            }
        }
        return index;
    }

    // Installs the native packet handler on this player's connection. @return true if the handler is in place
    private boolean installNativeHandler(Player player, PlayerState state) {
        try {
            Object handle = Mappings.method(player.getClass(), "getHandle").invoke(player);
            io.netty.channel.Channel channel = NativeProtocol.channelOf(handle);
            if (channel == null) {
                throw new IllegalStateException("the player has no network channel");
            }
            Object connection = NativeProtocol.connectionOf(handle);
            state.setConnection(connection, channel);
            // The handler carries the player's state itself, so no lookup is needed per packet.
            NativeProtocol.install(channel, new NativeProtocol.OutboundHandler(this::intercept, state));
            return true;
        } catch (Throwable throwable) {
            if (nativeUnavailableLogged.compareAndSet(false, true)) {
                plugin.getLogger().log(Level.WARNING, "Raytrace could not install its native packet handler; protection is inactive for this player. (" + throwable + ")");
            }
            return false;
        }
    }

    // Sends a packet that skips this plugin's own handler, so it cannot be filtered again.
    private void sendDirect(PlayerState state, Object packet) {
        try {
            io.netty.channel.Channel channel = state.channel();
            if (channel != null) {
                io.netty.channel.ChannelHandlerContext context = channel.pipeline().context("raytrace");
                if (context != null) {
                    // A write from this context starts at the next handler towards the encoder.
                    context.writeAndFlush(packet);
                    return;
                }
            }
            Object connection = state.connection();
            if (connection != null) {
                NativeProtocol.send(connection, packet);
            }
        } catch (Throwable throwable) {
            plugin.getLogger().log(Level.FINE, "Could not send a packet directly", throwable);
        }
    }

    // Sends several packets past this plugin's handler with a single flush.
    private void sendDirectBatch(PlayerState state, List<Object> packets) {
        if (packets.size() < 2) {
            for (Object packet : packets) {
                sendDirect(state, packet);
            }
            return;
        }
        // No bundle: measured on 26.2, block changes sent inside one bundle often never showed on the client (cubes that stayed
        // fake although the plugin had sent them real), while the same packets written one by one with a single flush all did.
        int sent = 0;
        try {
            io.netty.channel.Channel channel = state.channel();
            io.netty.channel.ChannelHandlerContext context = channel == null ? null : channel.pipeline().context("raytrace");
            if (context != null) {
                for (; sent < packets.size(); sent++) {
                    context.write(packets.get(sent));
                }
                context.flush();
                return;
            }
        } catch (Throwable throwable) {
            plugin.getLogger().log(Level.FINE, "Could not send a packet batch directly", throwable);
        }
        // No handler context, or a failure part-way: send what is left one by one.
        for (int i = sent; i < packets.size(); i++) {
            sendDirect(state, packets.get(i));
        }
    }

    private enum PacketKind {
        CHUNK, BLOCK_UPDATE, SECTION_UPDATE, SPAWN, REMOVE, ENTITY, SOUND_ENTITY, SOUND, BLOCK_ENTITY, BLOCK_EVENT, EFFECT, EXPLOSION, BUNDLE, WAYPOINT, LIGHT, RESET, OTHER
    }

    // Every packet the plugin looks at, by its Mojang class name (nested classes by their own name).
    private static final Map<String, PacketKind> PACKET_NAMES = packetNames();

    private static Map<String, PacketKind> packetNames() {
        Map<String, PacketKind> names = new HashMap<>();
        kinds(names, PacketKind.CHUNK, "ClientboundLevelChunkWithLightPacket");
        kinds(names, PacketKind.BLOCK_UPDATE, "ClientboundBlockUpdatePacket", "ClientboundAddTransientBlockPacket");
        kinds(names, PacketKind.SECTION_UPDATE, "ClientboundSectionBlocksUpdatePacket");
        // Before 1.20.2 players have their own spawn packet; 1.18 also has separate mob and painting packets.
        kinds(names, PacketKind.SPAWN, "ClientboundAddEntityPacket", "ClientboundAddPlayerPacket", "ClientboundAddExperienceOrbPacket", "ClientboundAddMobPacket", "ClientboundAddPaintingPacket");
        kinds(names, PacketKind.WAYPOINT, "ClientboundTrackedWaypointPacket");
        kinds(names, PacketKind.LIGHT, "ClientboundLightUpdatePacket");
        // The client drops every entity it has when it receives one of these.
        kinds(names, PacketKind.RESET, "ClientboundRespawnPacket", "ClientboundLoginPacket", "ClientboundStartConfigurationPacket");
        kinds(names, PacketKind.REMOVE, "ClientboundRemoveEntitiesPacket");
        // "Pos", "Rot" and "PosRot" are the nested ClientboundMoveEntityPacket subclasses.
        kinds(names, PacketKind.ENTITY, "ClientboundMoveEntityPacket", "ClientboundTeleportEntityPacket", "ClientboundSetEntityMotionPacket", "ClientboundEntityEventPacket", "ClientboundSetEquipmentPacket", "ClientboundSetEntityDataPacket", "ClientboundAnimatePacket", "ClientboundMoveMinecartPacket", "ClientboundEntityPositionSyncPacket", "ClientboundRotateHeadPacket", "ClientboundUpdateAttributesPacket", "ClientboundUpdateMobEffectPacket", "ClientboundRemoveMobEffectPacket", "ClientboundHurtAnimationPacket", "ClientboundDamageEventPacket", "ClientboundSetPassengersPacket", "ClientboundTakeItemEntityPacket", "ClientboundProjectilePowerPacket", "ClientboundSwingAnimationPacket", "ClientboundDebugEntityValuePacket", "Pos", "Rot", "PosRot");
        kinds(names, PacketKind.SOUND_ENTITY, "ClientboundSoundEntityPacket");
        // Sounds by name had their own packet before 1.19.3.
        kinds(names, PacketKind.SOUND, "ClientboundSoundPacket", "ClientboundCustomSoundPacket");
        // Debug values (1.21.9+) are data about a block, like block-entity data.
        kinds(names, PacketKind.BLOCK_ENTITY, "ClientboundBlockEntityDataPacket", "ClientboundDebugBlockValuePacket");
        kinds(names, PacketKind.BLOCK_EVENT, "ClientboundBlockEventPacket", "ClientboundBlockDestructionPacket");
        // Explosions are left out on purpose: they carry the player's knockback, so they always pass.
        kinds(names, PacketKind.EFFECT, "ClientboundLevelEventPacket", "ClientboundLevelParticlesPacket");
        kinds(names, PacketKind.EXPLOSION, "ClientboundExplodePacket");
        kinds(names, PacketKind.BUNDLE, "ClientboundBundlePacket");
        return Map.copyOf(names);
    }

    private static void kinds(Map<String, PacketKind> names, PacketKind kind, String... packets) {
        for (String packet : packets) {
            names.put(packet, kind);
        }
    }

    // Classifies a packet class once; the per-packet work is then a single class-value lookup.
    private static final ClassValue<PacketKind> PACKET_KINDS = new ClassValue<>() {
        @Override
        protected PacketKind computeValue(Class<?> type) {
            return PACKET_NAMES.getOrDefault(Mappings.simpleName(type), PacketKind.OTHER);
        }
    };

    // For the startup self-check: every packet of this server the plugin reads, and what it cannot read in it.
    public static List<String> packetReadProblems(List<String> checked) {
        List<String> problems = new ArrayList<>();
        for (Map.Entry<String, PacketKind> entry : PACKET_NAMES.entrySet()) {
            Class<?> type = packetClass(entry.getKey());
            if (type == null) {
                // Not on this version.
                continue;
            }
            checked.add(entry.getKey());
            String problem = packetReadProblem(type, entry.getValue());
            if (problem != null) {
                problems.add(entry.getKey() + ": " + problem);
            }
        }
        liveReadProblems(problems);
        return problems;
    }

    // Reads real packets built here with the exact calls the masking uses: a member that resolves to the wrong field
    // (an obfuscated name shared with another field) only shows up when a value is actually read.
    private static void liveReadProblems(List<String> problems) {
        // The important-sound list matches by name: the explosion sound must read as one on this version.
        try {
            String explosion = soundName(NativeProtocol.staticField("net.minecraft.sounds.SoundEvents", "GENERIC_EXPLODE"));
            if (explosion == null || !explosion.toLowerCase(Locale.ROOT).contains("explode")) {
                problems.add("sound names: the explosion sound reads as " + explosion);
            }
        } catch (Throwable throwable) {
            problems.add("sound names: the explosion sound cannot be read (" + throwable + ")");
        }
        // The open-air fill asks a section whether it is all air: the top of the spawn column must say yes, its bottom no.
        try {
            World first = Bukkit.getWorlds().isEmpty() ? null : Bukkit.getWorlds().get(0);
            Location spawn = first == null ? null : first.getSpawnLocation();
            Object chunk = spawn == null ? null : NmsBlockReader.chunkAt(first, spawn.getBlockX() >> 4, spawn.getBlockZ() >> 4);
            if (chunk != null) {
                boolean top = NmsBlockReader.sectionHasOnlyAir(chunk, first.getMaxHeight() - 1);
                boolean bottom = NmsBlockReader.sectionHasOnlyAir(chunk, first.getMinHeight());
                if (!top || bottom) {
                    problems.add("section air check: the sky reads " + (top ? "as air" : "as not air") + " and the bedrock " + (bottom ? "as air" : "as not air") + " (the open-air fill reads blocks instead)");
                }
            }
        } catch (Throwable throwable) {
            problems.add("section air check: " + throwable);
        }
        // Light data starts one section below the world (NativeProtocol.LIGHT_SECTION_OFFSET): the light engine must agree, or the
        // light of fake blocks would be cleared in the wrong section.
        try {
            World first = Bukkit.getWorlds().isEmpty() ? null : Bukkit.getWorlds().get(0);
            Object lightEngine = first == null ? null : NativeProtocol.invokeIfPresent(NmsBlockReader.levelOf(first), "getLightEngine");
            Number minLightSection = lightEngine == null ? null : NativeProtocol.readNumber(lightEngine, "getMinLightSection");
            int expected = first == null ? 0 : (first.getMinHeight() >> 4) - NativeProtocol.LIGHT_SECTION_OFFSET;
            if (minLightSection != null && minLightSection.intValue() != expected) {
                problems.add("light sections: the light data starts at section " + minLightSection + " instead of " + expected + " (the light of fake blocks is cleared in the wrong place)");
            }
        } catch (Throwable throwable) {
            problems.add("light sections: " + throwable);
        }
        // A respawn packet names a dimension; each loaded world must be found again from its own.
        for (World world : Bukkit.getWorlds()) {
            Object dimension = NativeProtocol.invokeIfPresent(NmsBlockReader.levelOf(world), "dimension");
            World found = dimension == null ? null : worldOfDimension(dimension);
            if (found != world) {
                problems.add("world switch: the dimension of " + world.getName() + " leads to " + (found == null ? "no world" : found.getName()));
            }
        }
        try {
            Class<?> blockPos = Mappings.forName("net.minecraft.core.BlockPos");
            Object pos = blockPos.getConstructor(int.class, int.class, int.class).newInstance(11, -22, 33);
            Class<?> blockState = Mappings.forName("net.minecraft.world.level.block.state.BlockState");
            Object stone = Material.STONE.createBlockData().getClass().getMethod("getState").invoke(Material.STONE.createBlockData());
            Object update = Mappings.forName("net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket").getConstructor(blockPos, blockState).newInstance(pos, stone);
            Object read = NativeProtocol.get(update, "pos");
            int x = NativeProtocol.getInt(read, "x");
            int y = NativeProtocol.getInt(read, "y");
            int z = NativeProtocol.getInt(read, "z");
            if (x != 11 || y != -22 || z != 33) {
                problems.add("ClientboundBlockUpdatePacket: the block position reads as " + x + "," + y + "," + z + " instead of 11,-22,33");
            }
            int[] viaFields = packetBlockPos(update);
            if (viaFields == null || viaFields[0] != 11 || viaFields[1] != -22 || viaFields[2] != 33) {
                problems.add("block position reader: reads " + Arrays.toString(viaFields) + " instead of [11, -22, 33]");
            }
        } catch (Throwable throwable) {
            problems.add("ClientboundBlockUpdatePacket: the block position cannot be read (" + throwable + ")");
        }
        try {
            Object stone = Material.STONE.createBlockData().getClass().getMethod("getState").invoke(Material.STONE.createBlockData());
            Object section = NativeProtocol.newSectionBlocksUpdate(1, -2, 3, new short[]{(short) ((5 << 8) | (6 << 4) | 7)}, new Object[]{stone}, 1);
            if (section == null) {
                problems.add("ClientboundSectionBlocksUpdatePacket: a test packet cannot be built");
            } else {
                Object sectionPos = NativeProtocol.get(section, "sectionPos");
                int baseX = (int) NativeProtocol.invoke(sectionPos, "minBlockX");
                int baseY = (int) NativeProtocol.invoke(sectionPos, "minBlockY");
                int baseZ = (int) NativeProtocol.invoke(sectionPos, "minBlockZ");
                short[] positions = (short[]) NativeProtocol.get(section, "positions");
                Object[] states = (Object[]) NativeProtocol.get(section, "states");
                if (baseX != 16 || baseY != -32 || baseZ != 48 || positions.length != 1 || states.length != 1 || states[0] != stone) {
                    problems.add("ClientboundSectionBlocksUpdatePacket: reads section " + baseX + "," + baseY + "," + baseZ + " with " + positions.length + " entries instead of 16,-32,48 with 1");
                }
            }
        } catch (Throwable throwable) {
            problems.add("ClientboundSectionBlocksUpdatePacket: the section cannot be read (" + throwable + ")");
        }
        // Terrain changes of one scan go out as one bundle where the server has bundles: it must hold them in order.
        if (NativeProtocol.bundlesSupported()) {
            try {
                Object stone = Material.STONE.createBlockData().getClass().getMethod("getState").invoke(Material.STONE.createBlockData());
                Object first = NativeProtocol.newSectionBlocksUpdate(0, 0, 0, new short[]{1}, new Object[]{stone}, 1);
                Object second = NativeProtocol.newSectionBlocksUpdate(1, 0, 0, new short[]{2}, new Object[]{stone}, 1);
                Object bundle = NativeProtocol.newGameBundle(new ArrayList<>(List.of(first, second)));
                List<Object> inside = bundle == null ? null : NativeProtocol.bundleSubPackets(bundle);
                if (inside == null || inside.size() != 2 || inside.get(0) != first || inside.get(1) != second) {
                    problems.add("ClientboundBundlePacket: a bundle of terrain changes cannot be built");
                }
            } catch (Throwable throwable) {
                problems.add("ClientboundBundlePacket: a bundle of terrain changes cannot be built (" + throwable + ")");
            }
        }
    }

    private static Class<?> packetClass(String name) {
        String[] candidates = switch (name) {
            case "Pos", "Rot", "PosRot" -> new String[]{"net.minecraft.network.protocol.game.ClientboundMoveEntityPacket$" + name};
            default -> new String[]{"net.minecraft.network.protocol.game." + name, "net.minecraft.network.protocol.common." + name};
        };
        for (String candidate : candidates) {
            try {
                return Mappings.forName(candidate, false, RaytraceEngine.class.getClassLoader());
            } catch (ClassNotFoundException | LinkageError missing) {
                // next package
            }
        }
        return null;
    }

    // What the engine cannot read in a packet class of this kind, or null.
    private static String packetReadProblem(Class<?> type, PacketKind kind) {
        String simple = Mappings.simpleName(type);
        return switch (kind) {
            case ENTITY, SOUND_ENTITY -> simple.equals("ClientboundMoveEntityPacket") || NativeProtocol.hasIntField(type, ENTITY_ID_FIELDS) ? null : "no entity id";
            case SPAWN -> spawnReadProblem(type, simple);
            case SOUND -> !hasPosition(type) ? "no position" : NativeProtocol.hasMember(type, "getSound") || NativeProtocol.hasMember(type, "sound") || NativeProtocol.hasMember(type, "getName") ? null : "no sound name";
            case EFFECT -> hasPosition(type) ? null : "no position";
            case BLOCK_ENTITY, BLOCK_EVENT -> anyMember(type, BLOCK_POS_FIELDS) ? null : "no block position";
            case BLOCK_UPDATE -> NativeProtocol.hasMember(type, "pos") && NativeProtocol.hasMember(type, "blockState") ? null : "no position or block state";
            case BUNDLE -> NativeProtocol.hasMember(type, "subPackets") || NativeProtocol.hasMember(type, "packets") ? null : "no sub-packets";
            // The world switch is taken from these packets; the configuration packet names no world.
            case RESET -> simple.equals("ClientboundStartConfigurationPacket") || NativeProtocol.hasMember(type, "commonPlayerSpawnInfo") || NativeProtocol.hasMember(type, "getDimension") || NativeProtocol.hasMember(type, "dimension") ? null : "no dimension";
            default -> null;
        };
    }

    private static String spawnReadProblem(Class<?> type, String simple) {
        if (!NativeProtocol.hasIntField(type, SPAWN_ID_FIELDS)) {
            return "no entity id";
        }
        if (!simple.equals("ClientboundAddExperienceOrbPacket") && !anyMember(type, UUID_ACCESSORS)) {
            return "no UUID";
        }
        if (!NativeProtocol.hasMember(type, "getX") && !NativeProtocol.hasMember(type, "getPos")) {
            return "no position";
        }
        if (simple.equals("ClientboundAddMobPacket")) {
            return entityTypeById(0) != null ? null : "the entity type registry cannot be read";
        }
        if (simple.equals("ClientboundAddEntityPacket")) {
            return NativeProtocol.hasMember(type, "getType") && hasPosition(type) ? null : "no entity type or position";
        }
        return null;
    }

    private static boolean hasPosition(Class<?> type) {
        return (anyMember(type, X_ACCESSORS) && anyMember(type, Y_ACCESSORS) && anyMember(type, Z_ACCESSORS)) || anyMember(type, ORIGIN_FIELDS);
    }

    private static boolean anyMember(Class<?> type, String[] names) {
        for (String name : names) {
            if (NativeProtocol.hasMember(type, name)) {
                return true;
            }
        }
        return false;
    }

    // The names an entity id can have in the entity packets of the supported versions.
    private static final String[] ENTITY_ID_FIELDS = {"id", "entityId", "entity", "vehicle", "itemId"};
    private static final String[] SPAWN_ID_FIELDS = {"id", "entityId"};

    // @return the packet to forward, a private replacement, or null to drop it
    private Object intercept(Object owner, Object packet) {
        try {
            PacketKind kind = PACKET_KINDS.get(packet.getClass());
            if (kind == PacketKind.OTHER) {
                return packet;
            }
            return interceptKind((PlayerState) owner, packet, kind);
        } catch (Throwable throwable) {
            // Never swallow a packet because of a plugin failure: the protection is important, but breaking the connection is worse.
            return packet;
        }
    }

    private Object interceptKind(PlayerState state, Object packet, PacketKind kind) {
        switch (kind) {
            case BUNDLE -> {
                return rewriteBundle(state, packet);
            }
            case REMOVE -> {
                return filterRemovePacket(state, packet);
            }
            case RESET -> {
                // Everything after this packet belongs to the world it names; nothing earned in the old one may show there.
                state.onClientReset(worldOfSpawnPacket(packet));
                return packet;
            }
            case SPAWN -> {
                // Drop the spawn for this connection only. What the client does get is recorded even for exempt viewers (locator bar).
                World spawnWorld = state.world();
                WorldSettings spawnSettings = spawnWorld == null ? null : config.worldSettings(spawnWorld);
                boolean drop = spawnSettings != null && !state.bypassed() && spawnSettings.enabled() && handleSpawnPacket(state, spawnWorld, spawnSettings, packet);
                if (!drop) {
                    noteClientSpawn(state, packet);
                }
                return drop ? null : packet;
            }
            default -> {
                // handled below, behind the common checks
            }
        }
        if ((kind == PacketKind.ENTITY || kind == PacketKind.SOUND_ENTITY) && !state.hasHiddenEntities()) {
            return packet;
        }
        if (kind == PacketKind.WAYPOINT && !config.hideLocatorPositions()) {
            return packet;
        }
        World world = state.world();
        if (world == null || state.bypassed()) {
            if (kind == PacketKind.CHUNK && world != null) {
                noteUnmaskedChunk(state, packet);
            }
            return packet;
        }
        WorldSettings worldSettings = config.worldSettings(world);
        if (!worldSettings.enabled()) {
            // A disabled world must stay completely untouched, including its effects and sounds.
            return packet;
        }
        switch (kind) {
            case CHUNK -> {
                // Send this player a privately masked copy; never swallow the chunk.
                if (!worldSettings.terrainMaskingEnabled()) {
                    return packet;
                }
                Object masked = maskChunkDataPacket(state, world, worldSettings, packet);
                if (masked != null) {
                    return masked;
                }
                if (loggedFirstChunkMaskFailure.compareAndSet(false, true)) {
                    plugin.getLogger().warning("Raytrace could not mask a chunk packet; that chunk may show its real blocks until it is resent. The protection keeps running for other packets. (Further occurrences are not logged.)");
                }
                return packet;
            }
            case BLOCK_UPDATE -> {
                return maskBlockUpdatePacket(state, world, worldSettings, packet);
            }
            case SECTION_UPDATE -> {
                return maskSectionBlocksUpdatePacket(state, world, worldSettings, packet);
            }
            case ENTITY -> {
                return hideEntityPacket(state, packet) ? null : packet;
            }
            case SOUND_ENTITY -> {
                // A hidden entity's noise stays hidden, but important sounds always play.
                return hideEntityPacket(state, packet) && !isImportantSound(packet) ? null : packet;
            }
            case SOUND -> {
                return hideSoundPacket(state, world, packet) ? null : packet;
            }
            case BLOCK_ENTITY -> {
                // Chests, signs and other block entities are separate packets; hiding the chunk section alone does not stop a late block-entity update.
                return hideBlockEntityPacket(state, world, worldSettings, packet) ? null : packet;
            }
            case BLOCK_EVENT -> {
                return hideBlockEventPacket(state, world, worldSettings, packet) ? null : packet;
            }
            case EFFECT -> {
                return hideEffectPacket(state, world, packet) ? null : packet;
            }
            case EXPLOSION -> {
                return filterExplosion(state, world, worldSettings, packet);
            }
            case LIGHT -> {
                // The packet is shared by every player tracking the chunk, so this player gets a copy with the light of their fake
                // blocks cleared. Light above the mask ceiling is real and stays as it is.
                if (!worldSettings.terrainMaskingEnabled()) {
                    return packet;
                }
                int chunkX = NativeProtocol.getInt(packet, "x");
                int chunkZ = NativeProtocol.getInt(packet, "z");
                CeilingEntry lightCeilings = pointEntry(world, worldSettings, chunkX, chunkZ);
                int[] ceilings = lightCeilings != null ? lightCeilings.ceilings() : flatCeilings(worldSettings, world);
                Object maskedLight = NativeProtocol.maskLightUpdate(packet, chunkX, chunkZ, world.getMinHeight(), ceilings, visibilityFor(state));
                return maskedLight != null ? maskedLight : packet;
            }
            case WAYPOINT -> {
                return rewriteWaypoint(state, packet);
            }
            default -> {
                return packet;
            }
        }
    }

    private static void noteUnmaskedChunk(PlayerState state, Object packet) {
        try {
            state.noteUnmaskedChunk(NativeProtocol.getInt(packet, "x"), NativeProtocol.getInt(packet, "z"));
        } catch (RuntimeException ignored) {
        }
    }

    private Object filterExplosion(PlayerState state, World world, WorldSettings worldSettings, Object packet) {
        if (!worldSettings.terrainMaskingEnabled()) {
            return packet;
        }
        Object value = NativeProtocol.readFirstField(packet, TO_BLOW_FIELDS);
        if (!(value instanceof List<?> blocks) || blocks.isEmpty()) {
            return packet;
        }
        List<Object> kept = null;
        try {
            int minY = world.getMinHeight();
            int maskCeiling = worldSettings.maskCeilingY();
            int gridSize = config.blockGrid().size();
            for (int i = 0, size = blocks.size(); i < size; i++) {
                Object position = blocks.get(i);
                int x = NativeProtocol.getInt(position, "x");
                int y = NativeProtocol.getInt(position, "y");
                int z = NativeProtocol.getInt(position, "z");
                boolean hidden = y >= minY && y < maskCeiling && !state.isBlockVisible(x, y, z, gridSize) && y < fakeTop(world, x, z, liveCeilings(world, worldSettings, x, z));
                if (hidden) {
                    if (kept == null) {
                        kept = new ArrayList<>(blocks.subList(0, i));
                    }
                } else if (kept != null) {
                    kept.add(position);
                }
            }
        } catch (RuntimeException exception) {
            return packet;
        }
        if (kept == null) {
            return packet;
        }
        Object copy = NativeProtocol.withField(packet, "toBlow", kept);
        return copy == null ? packet : copy;
    }

    // Locator bar (1.21.6+): an entity the client does not have gets only a direction, never its exact position.
    private Object rewriteWaypoint(PlayerState state, Object packet) {
        String operation;
        Object waypoint;
        UUID uuid;
        String type;
        try {
            operation = ((Enum<?>) NativeProtocol.invoke(packet, "operation")).name();
            waypoint = NativeProtocol.invoke(packet, "waypoint");
            Object identifier = NativeProtocol.invoke(waypoint, "id");
            Object left = NativeProtocol.invoke(identifier, "left");
            if (!(left instanceof java.util.Optional<?> optional) || optional.isEmpty() || !(optional.get() instanceof UUID value)) {
                return packet;
            }
            uuid = value;
            type = ((Enum<?>) NativeProtocol.get(waypoint, "type")).name();
        } catch (RuntimeException exception) {
            return packet;
        }
        if ("UNTRACK".equals(operation)) {
            state.forgetConvertedWaypoint(uuid);
            return packet;
        }
        boolean precise = "VEC3I".equals(type) || "CHUNK".equals(type);
        boolean converted = state.isWaypointConverted(uuid);
        // Only an entity the client already has is pinned exactly; anything else gets the direction alone.
        if (!state.isOnClient(uuid)) {
            if (!precise) {
                return packet;
            }
            // An exact position must never go out: on any failure the update is dropped.
            double[] position = waypointPosition(waypoint, type);
            if (position == null || !state.hasEye()) {
                return null;
            }
            Object icon;
            try {
                icon = NativeProtocol.invoke(waypoint, "icon");
            } catch (RuntimeException exception) {
                return null;
            }
            // Same formula as the server's own azimuth waypoints: atan2 of the receiver-minus- source vector rotated 90 degrees clockwise.
            double vx = state.eyeX() - position[0];
            double vz = state.eyeZ() - position[1];
            float azimuth = (float) Math.atan2(vx, -vz);
            Object replacement;
            if ("TRACK".equals(operation)) {
                replacement = NativeProtocol.newAzimuthWaypoint("TRACK", uuid, icon, azimuth);
            } else if (converted) {
                replacement = NativeProtocol.newAzimuthWaypoint("UPDATE", uuid, icon, azimuth);
            } else {
                // An update cannot change a waypoint's type: replace it, as the server does.
                Object remove = NativeProtocol.newWaypointRemove(uuid);
                Object track = NativeProtocol.newAzimuthWaypoint("TRACK", uuid, icon, azimuth);
                replacement = remove == null || track == null ? null : NativeProtocol.newGameBundle(new ArrayList<>(List.of(remove, track)));
            }
            if (replacement == null) {
                return null;
            }
            state.markWaypointConverted(uuid);
            return replacement;
        }
        if (!converted) {
            return packet;
        }
        state.forgetConvertedWaypoint(uuid);
        if ("TRACK".equals(operation) || !precise) {
            return packet;
        }
        // Visible again, and the client still holds the direction-only waypoint: swap the exact one back in.
        Object remove = NativeProtocol.newWaypointRemove(uuid);
        Object track = NativeProtocol.newWaypointPacket("TRACK", waypoint);
        Object rebuilt = remove == null || track == null ? null : NativeProtocol.newGameBundle(new ArrayList<>(List.of(remove, track)));
        return rebuilt == null ? packet : rebuilt;
    }

    // The horizontal position (x, z) a precise waypoint points at, or null.
    private static double[] waypointPosition(Object waypoint, String type) {
        try {
            if ("VEC3I".equals(type)) {
                Object vector = NativeProtocol.get(waypoint, "vector");
                Number x = NativeProtocol.readNumber(vector, X_ACCESSORS);
                Number z = NativeProtocol.readNumber(vector, Z_ACCESSORS);
                return x == null || z == null ? null : new double[]{x.intValue() + 0.5, z.intValue() + 0.5};
            }
            Object chunk = NativeProtocol.get(waypoint, "chunkPos");
            Number x = NativeProtocol.readNumber(chunk, CHUNK_X_ACCESSORS);
            Number z = NativeProtocol.readNumber(chunk, CHUNK_Z_ACCESSORS);
            return x == null || z == null ? null : new double[]{x.intValue() * 16 + 8.0, z.intValue() * 16 + 8.0};
        } catch (RuntimeException exception) {
            return null;
        }
    }

    // Filters the packets inside a bundle, so a hidden spawn never reaches the client.
    private Object rewriteBundle(PlayerState state, Object bundle) {
        List<Object> packets = NativeProtocol.bundleSubPackets(bundle);
        if (packets == null) {
            return bundle;
        }
        List<Object> result = null;
        for (int i = 0; i < packets.size(); i++) {
            Object packet = packets.get(i);
            Object handled = intercept(state, packet);
            if (handled != packet && result == null) {
                result = new ArrayList<>(packets.subList(0, i));
            }
            if (result != null && handled != null) {
                List<Object> nested = handled != packet && PACKET_KINDS.get(handled.getClass()) == PacketKind.BUNDLE ? NativeProtocol.bundleSubPackets(handled) : null;
                if (nested != null) {
                    // A replacement that is itself a bundle (waypoint swap): bundles cannot nest.
                    result.addAll(nested);
                } else {
                    result.add(handled);
                }
            }
        }
        if (result == null) {
            return bundle;
        }
        if (result.isEmpty()) {
            return null;
        }
        Object rebuilt = NativeProtocol.newBundle(bundle, result);
        if (rebuilt == null && loggedFirstBundleFailure.compareAndSet(false, true)) {
            plugin.getLogger().warning("Raytrace could not rebuild a packet bundle; the affected bundle was sent unfiltered. The periodic scan still hides entities, but a spawn may be visible for a moment on this server version.");
        }
        return rebuilt == null ? bundle : rebuilt;
    }

    // Whether the entity this packet is about is hidden from the viewer.
    private boolean hideEntityPacket(PlayerState state, Object packet) {
        if (!state.hasHiddenEntities()) {
            // The overwhelmingly common case: nothing is hidden, so the id is never even read.
            return false;
        }
        int entityId = NativeProtocol.readEntityId(packet, ENTITY_ID_FIELDS);
        return entityId != NativeProtocol.NO_ENTITY_ID && state.isEntityHidden(entityId);
    }

    // Prunes bookkeeping on removes; a remove for an entity the client never got is dropped.
    private Object filterRemovePacket(PlayerState state, Object packet) {
        int[] ids;
        try {
            ids = NativeProtocol.removeEntityIds(packet);
        } catch (RuntimeException exception) {
            return packet;
        }
        for (int id : ids) {
            state.noteClientRemove(id);
        }
        if (!state.hasHiddenEntities() && !state.hasKnownSpawns()) {
            // Nothing this client knows is tracked, so every id can pass through untouched.
            return packet;
        }
        int[] keep = null;
        int kept = 0;
        for (int i = 0; i < ids.length; i++) {
            int entityId = ids[i];
            if (state.isEntityHidden(entityId)) {
                // The server stopped tracking it (despawned, died or left range): forget it entirely so it is never replayed as a ghost.
                state.unhideEntity(entityId);
                if (keep == null) {
                    keep = new int[ids.length];
                    System.arraycopy(ids, 0, keep, 0, i);
                    kept = i;
                }
            } else {
                state.forgetSpawn(entityId);
                if (keep != null) {
                    keep[kept++] = entityId;
                }
            }
        }
        if (keep == null) {
            return packet;
        }
        if (kept == 0) {
            return null;
        }
        Object copy = NativeProtocol.newRemoveEntities(Arrays.copyOf(keep, kept));
        return copy == null ? packet : copy;
    }

    // What an entity type is, and how big; read once per type from a spawn packet.
    private record SpawnType(EntityKind kind, double width, double height) {}

    private final Map<Object, SpawnType> spawnTypes = new ConcurrentHashMap<>();

    // Older servers (before 1.21.5) spawn experience orbs with a packet of their own that has no entity type in it.
    private static final SpawnType LEGACY_ORB = new SpawnType(EntityKind.ITEM, 0.5, 0.5);
    // Spawn packets that say what they are by their class (players before 1.20.2, mobs and paintings on 1.18).
    private static final SpawnType LEGACY_PLAYER = new SpawnType(EntityKind.PLAYER, 0.6, 1.8);
    private static final SpawnType LEGACY_MOB = new SpawnType(EntityKind.MOB, 0.6, 1.8);
    private static final SpawnType LEGACY_PAINTING = new SpawnType(EntityKind.DECOR, 1.0, 1.0);

    // Marks a spawn packet class that carries a real entity type.
    private static final SpawnType BY_TYPE = new SpawnType(EntityKind.OTHER, 0, 0);
    // The fixed answer for legacy spawn packet classes, classified once per class.
    private static final ClassValue<SpawnType> FIXED_SPAWN_TYPES = new ClassValue<>() {
        @Override
        protected SpawnType computeValue(Class<?> type) {
            return switch (Mappings.simpleName(type)) {
                case "ClientboundAddPlayerPacket" -> LEGACY_PLAYER;
                case "ClientboundAddMobPacket" -> LEGACY_MOB;
                case "ClientboundAddPaintingPacket" -> LEGACY_PAINTING;
                case "ClientboundAddExperienceOrbPacket" -> LEGACY_ORB;
                default -> BY_TYPE;
            };
        }
    };

    private SpawnType spawnTypeOf(Object packet) {
        SpawnType fixed = FIXED_SPAWN_TYPES.get(packet.getClass());
        if (fixed == LEGACY_MOB) {
            // The 1.18 mob packet carries the type as a registry id: resolve it for the real size.
            return legacyMobSpawnType(packet);
        }
        if (fixed != BY_TYPE) {
            return fixed;
        }
        Object type;
        try {
            type = NativeProtocol.invoke(packet, "getType");
        } catch (RuntimeException exception) {
            return null;
        }
        return spawnTypeOfType(type);
    }

    // Resolved 1.18 mob types by registry id; races only redo the same lookup.
    private final SpawnType[] legacyMobTypes = new SpawnType[1024];

    private SpawnType legacyMobSpawnType(Object packet) {
        Object raw;
        try {
            raw = NativeProtocol.invoke(packet, "getType");
        } catch (RuntimeException exception) {
            return LEGACY_MOB;
        }
        if (!(raw instanceof Integer id) || id < 0 || id >= legacyMobTypes.length) {
            return LEGACY_MOB;
        }
        SpawnType cached = legacyMobTypes[id];
        if (cached != null) {
            return cached;
        }
        SpawnType resolved = spawnTypeOfType(entityTypeById(id));
        // Only living things come through this packet, so an unrecognised type is still a mob.
        resolved = resolved == null ? LEGACY_MOB : resolved.kind() == EntityKind.OTHER ? new SpawnType(EntityKind.MOB, resolved.width(), resolved.height()) : resolved;
        legacyMobTypes[id] = resolved;
        return resolved;
    }

    private static volatile Object entityTypeRegistry;
    private static volatile java.lang.reflect.Method entityTypeById;

    // The EntityType with this registry id (1.18), or null.
    private static Object entityTypeById(int id) {
        try {
            java.lang.reflect.Method byId = entityTypeById;
            Object registry = entityTypeRegistry;
            if (byId == null || registry == null) {
                registry = Mappings.field(Mappings.forName("net.minecraft.core.Registry"), "ENTITY_TYPE").get(null);
                byId = Mappings.method(registry.getClass(), "byId", int.class);
                byId.setAccessible(true);
                entityTypeRegistry = registry;
                entityTypeById = byId;
            }
            return byId.invoke(registry, id);
        } catch (Throwable throwable) {
            return null;
        }
    }

    private SpawnType spawnTypeOfType(Object type) {
        if (type == null) {
            return null;
        }
        SpawnType cached = spawnTypes.get(type);
        if (cached != null) {
            return cached;
        }
        EntityKind kind = null;
        try {
            Object base = NativeProtocol.invoke(type, "getBaseClass");
            if (base instanceof Class<?> baseClass) {
                kind = EntityKinds.of(baseClass);
            }
        } catch (RuntimeException ignored) {
            // No base class accessor on this version: fall back to the Bukkit type below.
        }
        // Newer versions return the base Entity class for every type, so only a non-OTHER answer is trusted.
        if (kind == null || kind == EntityKind.OTHER) {
            EntityKind byBukkit = kindFromBukkitType(type);
            if (byBukkit != null) {
                kind = byBukkit;
            }
        }
        if (kind == null) {
            kind = EntityKind.OTHER;
        }
        double width = 0.6;
        double height = 1.8;
        try {
            Number w = (Number) NativeProtocol.invoke(type, "getWidth");
            Number h = (Number) NativeProtocol.invoke(type, "getHeight");
            width = w.doubleValue();
            height = h.doubleValue();
        } catch (RuntimeException ignored) {
            // keep the default size
        }
        SpawnType resolved = new SpawnType(kind, width, height);
        spawnTypes.put(type, resolved);
        return resolved;
    }

    // Classifies an NMS entity type through the Bukkit registry and its entity class; null if the registry does not know it.
    private static EntityKind kindFromBukkitType(Object type) {
        String path = registryPath(type);
        if (path == null || path.isEmpty()) {
            return null;
        }
        org.bukkit.entity.EntityType bukkitType = null;
        try {
            bukkitType = org.bukkit.Registry.ENTITY_TYPE.get(org.bukkit.NamespacedKey.minecraft(path));
        } catch (RuntimeException ignored) {
            // keep the null: an unknown type stays unclassified below
        }
        if (bukkitType == null && path.equals("lightning_bolt")) {
            // The NMS description id differs from the registry key for this one type.
            try {
                bukkitType = org.bukkit.Registry.ENTITY_TYPE.get(org.bukkit.NamespacedKey.minecraft("lightning"));
            } catch (RuntimeException ignored) {
                // keep the null
            }
        }
        if (bukkitType == null) {
            return null;
        }
        Class<?> entityClass;
        try {
            entityClass = bukkitType.getEntityClass();
        } catch (RuntimeException ignored) {
            return null;
        }
        if (entityClass == null) {
            return null;
        }
        return BUKKIT_KINDS.get(entityClass);
    }

    // Bukkit entity types newer than 1.18, looked up by name; null where the server has none.
    private static final Class<?> DISPLAY = optionalClass("org.bukkit.entity.Display");
    private static final Class<?> INTERACTION = optionalClass("org.bukkit.entity.Interaction");
    private static final Class<?> OMINOUS_SPAWNER = optionalClass("org.bukkit.entity.OminousItemSpawner");

    private static Class<?> optionalClass(String name) {
        try {
            return Class.forName(name, false, RaytraceEngine.class.getClassLoader());
        } catch (ClassNotFoundException | LinkageError exception) {
            return null;
        }
    }

    private static boolean is(Class<?> optional, Class<?> type) {
        return optional != null && optional.isAssignableFrom(type);
    }

    // The hiding category of a Bukkit entity class; matches EntityKinds for server classes.
    private static final ClassValue<EntityKind> BUKKIT_KINDS = new ClassValue<>() {
        @Override
        protected EntityKind computeValue(Class<?> type) {
            if (Player.class.isAssignableFrom(type)) {
                return EntityKind.PLAYER;
            }
            if (is(DISPLAY, type) || Hanging.class.isAssignableFrom(type) || org.bukkit.entity.ArmorStand.class.isAssignableFrom(type)) {
                return EntityKind.DECOR;
            }
            if (LivingEntity.class.isAssignableFrom(type)) {
                return EntityKind.MOB;
            }
            if (Vehicle.class.isAssignableFrom(type)) {
                return EntityKind.VEHICLE;
            }
            if (Item.class.isAssignableFrom(type) || org.bukkit.entity.ExperienceOrb.class.isAssignableFrom(type)) {
                return EntityKind.ITEM;
            }
            if (org.bukkit.entity.Projectile.class.isAssignableFrom(type)) {
                return EntityKind.PROJECTILE;
            }
            if (org.bukkit.entity.FallingBlock.class.isAssignableFrom(type) || org.bukkit.entity.TNTPrimed.class.isAssignableFrom(type) || org.bukkit.entity.EnderCrystal.class.isAssignableFrom(type) || org.bukkit.entity.EnderSignal.class.isAssignableFrom(type) || org.bukkit.entity.EvokerFangs.class.isAssignableFrom(type) || org.bukkit.entity.AreaEffectCloud.class.isAssignableFrom(type) || is(INTERACTION, type) || is(OMINOUS_SPAWNER, type)) {
                return EntityKind.MISC;
            }
            return EntityKind.OTHER;
        }
    };

    // The registry path of an NMS entity type ("chicken" for entity.minecraft.chicken).
    private static String registryPath(Object type) {
        String description = null;
        try {
            Object value = NativeProtocol.invoke(type, "getDescriptionId");
            if (value instanceof String text) {
                description = text;
            }
        } catch (RuntimeException ignored) {
            // fall back to toString() below
        }
        if (description == null || description.isEmpty()) {
            description = String.valueOf(type);
        }
        String lower = description.toLowerCase(Locale.ROOT);
        int dot = lower.lastIndexOf('.');
        String path = dot >= 0 ? lower.substring(dot + 1) : lower;
        // A description like "EntityType{minecraft:chicken}" is not expected, but strip any trailing decoration so the registry path stays clean.
        int brace = path.indexOf('}');
        if (brace >= 0) {
            path = path.substring(0, brace);
        }
        int colon = path.lastIndexOf(':');
        if (colon >= 0) {
            path = path.substring(colon + 1);
        }
        return path;
    }

    // Checks a spawn packet before it reaches the client. True means drop it; the spawn is kept for a later reveal.
    private boolean handleSpawnPacket(PlayerState state, World world, WorldSettings worldSettings, Object packet) {
        if (!worldSettings.hidesAnyEntity()) {
            return false;
        }
        int entityId = NativeProtocol.readEntityId(packet, SPAWN_ID_FIELDS);
        if (entityId == NativeProtocol.NO_ENTITY_ID) {
            return false;
        }
        if (state.isEntityHidden(entityId)) {
            // Introduced again while we are hiding it: keep it hidden.
            return true;
        }
        if (entityId == state.vehicleId()) {
            // Never withhold what the viewer is riding: the client would dismount and desync.
            return false;
        }
        SpawnType type = spawnTypeOf(packet);
        if (type == null || !worldSettings.hides(type.kind())) {
            return false;
        }
        if (type.kind() == EntityKind.PROJECTILE && state.viewerId() != -1 && spawnData(packet) == state.viewerId()) {
            // A projectile's spawn data is its owner's id: the viewer's own projectiles always stay visible.
            return false;
        }
        // Keep the packet before it can be swallowed: it is the fallback for bringing the entity back if the tracker cannot re-introduce it.
        state.rememberSpawn(entityId, packet);
        if (state.recentlyRevealed(entityId)) {
            return false;
        }

        double x;
        double y;
        double z;
        UUID uuid;
        try {
            if (NativeProtocol.hasMember(packet.getClass(), "getX")) {
                x = ((Number) NativeProtocol.invoke(packet, "getX")).doubleValue();
                y = ((Number) NativeProtocol.invoke(packet, "getY")).doubleValue();
                z = ((Number) NativeProtocol.invoke(packet, "getZ")).doubleValue();
            } else {
                // The 1.18 painting packet has only the block it hangs on.
                Object pos = NativeProtocol.invoke(packet, "getPos");
                x = NativeProtocol.readNumber(pos, X_ACCESSORS).doubleValue() + 0.5;
                y = NativeProtocol.readNumber(pos, Y_ACCESSORS).doubleValue() + 0.5;
                z = NativeProtocol.readNumber(pos, Z_ACCESSORS).doubleValue() + 0.5;
            }
        } catch (RuntimeException exception) {
            // Unknown packet shape: leave it to the periodic scan rather than risk hiding a spawn the plugin cannot reason about.
            return false;
        }
        // The legacy experience-orb packet carries no UUID; the periodic scan finds the orb by its id, and the kept spawn packet brings it back.
        uuid = spawnUuid(packet);

        // An underground spawn is withheld at any distance; the periodic scan reveals it once it is visible.
        if (isEntityInHiddenTerrain(state, world, worldSettings, x, y, z)) {
            state.hideEntity(entityId, uuid, state.takeSpawn(entityId));
            return true;
        }

        if (!state.hasEye()) {
            return false;
        }
        double ex = state.eyeX();
        double ey = state.eyeY();
        double ez = state.eyeZ();
        double dx = x - ex;
        double dy = y - ey;
        double dz = z - ez;
        double radius = config.entityGrid().scanRadiusBlocks();
        // The same box as the periodic scan; outside it the server's tracker decides.
        if (Math.abs(dx) > radius || Math.abs(dy) > radius || Math.abs(dz) > radius) {
            return false;
        }

        boolean hidden;
        try {
            hidden = isEntityOccluded(state, world, worldSettings, ex, ey, ez, x, y, z, type.width(), type.height(), config.entityGrid().occlusionBlocks(), true);
        } catch (RuntimeException exception) {
            if (loggedFirstOcclusionFailure.compareAndSet(false, true)) {
                plugin.getLogger().log(Level.WARNING, "Entity occlusion check failed at least once (further occurrences are not logged) - the affected spawn is left visible for now", exception);
            }
            return false;
        }

        if (hidden) {
            state.hideEntity(entityId, uuid, state.takeSpawn(entityId));
            return true;
        }
        return false;
    }

    private static final String[] UUID_ACCESSORS = {"getUUID", "getPlayerId"};

    // The UUID of a spawn packet (getPlayerId on the pre-1.20.2 player packet), or null.
    private static UUID spawnUuid(Object packet) {
        for (String accessor : UUID_ACCESSORS) {
            if (NativeProtocol.invokeIfPresent(packet, accessor) instanceof UUID uuid) {
                return uuid;
            }
        }
        return null;
    }

    // The world a login or respawn packet sends the client into, or null if it names none or cannot be read.
    static World worldOfSpawnPacket(Object packet) {
        Object dimension = NativeProtocol.spawnDimension(packet);
        return dimension == null ? null : worldOfDimension(dimension);
    }

    // The loaded world whose server level has this dimension key. Rare (logins, respawns), so the worlds are simply walked.
    static World worldOfDimension(Object dimension) {
        try {
            for (World candidate : Bukkit.getWorlds()) {
                Object level = NmsBlockReader.levelOf(candidate);
                if (level != null && dimension.equals(NativeProtocol.invokeIfPresent(level, "dimension"))) {
                    return candidate;
                }
            }
        } catch (RuntimeException exception) {
            // The world list changed while it was walked: treated as unknown.
        }
        return null;
    }

    // Records an entity spawn that is going out to the client.
    private void noteClientSpawn(PlayerState state, Object packet) {
        int entityId = NativeProtocol.readEntityId(packet, SPAWN_ID_FIELDS);
        if (entityId == NativeProtocol.NO_ENTITY_ID) {
            return;
        }
        // A projectile's spawn data is its owner's id: the viewer's own ones are remembered, so the scan never asks the entity.
        // The data is checked first: it rarely names the viewer, so the type is looked up only then.
        int viewerId = state.viewerId();
        if (viewerId != -1 && spawnData(packet) == viewerId) {
            SpawnType type = spawnTypeOf(packet);
            if (type != null && type.kind() == EntityKind.PROJECTILE) {
                state.markOwnProjectile(entityId);
            }
        }
        try {
            UUID uuid = spawnUuid(packet);
            if (uuid != null) {
                state.noteClientSpawn(entityId, uuid);
            }
        } catch (RuntimeException exception) {
            // The legacy experience-orb packet has no UUID, and orbs have no waypoint.
        }
    }

    // The int "data" of a spawn packet (the owner id for projectiles), or Integer.MIN_VALUE.
    private static int spawnData(Object packet) {
        // The legacy spawn packets have no data: a cached miss, not an exception per spawn.
        Object value = NativeProtocol.invokeIfPresent(packet, "getData");
        return value instanceof Number number ? number.intValue() : Integer.MIN_VALUE;
    }

    // Whether an effect packet (particles, level events) must be swallowed.
    private boolean hideEffectPacket(PlayerState state, World world, Object packet) {
        if (!config.hideEffects()) {
            return false;
        }
        double[] origin = packetPosition(packet);
        return origin != null && isEffectHidden(state, world, config.worldSettings(world), origin[0], origin[1], origin[2]);
    }

    // Mutes only far-away sounds that are also behind solid blocks.
    private boolean hideSoundPacket(PlayerState state, World world, Object packet) {
        if (!config.hideEffects()) {
            return false;
        }
        double[] origin = packetPosition(packet);
        if (origin == null || !isFarAndOccluded(state, world, origin[0], origin[1], origin[2])) {
            return false;
        }
        // The name lookup is the slow part, so it only runs for sounds that would be muted.
        return !isImportantSound(packet);
    }

    // Critical world sounds stay audible even through terrain.
    private boolean isImportantSound(Object packet) {
        String[] important = config.importantSounds();
        if (important.length == 0) {
            return false;
        }
        String id = soundId(packet);
        if (id == null) {
            return false;
        }
        String lower = id.toLowerCase(Locale.ROOT);
        for (String part : important) {
            if (lower.contains(part)) {
                return true;
            }
        }
        return false;
    }

    // Reads the registry name of the sound carried by a sound packet.
    private static String soundId(Object packet) {
        try {
            Object holder = NativeProtocol.invokeIfPresent(packet, "getSound");
            if (holder == null) {
                holder = NativeProtocol.readFirstField(packet, SOUND_FIELDS);
            }
            if (holder == null) {
                // The pre-1.19.3 custom sound packet names its sound directly.
                Object name = NativeProtocol.invokeIfPresent(packet, "getName");
                return name == null ? null : name.toString();
            }
            return soundName(holder);
        } catch (Throwable throwable) {
            return null;
        }
    }

    // The registry name of a sound holder (1.19.3+) or sound event (before), or null.
    static String soundName(Object holder) {
        // Direct holders have no registry key; they fall through to the event location.
        if (NativeProtocol.invokeIfPresent(holder, "getRegisteredName") instanceof String value) {
            return value;
        }
        // A Holder before the event itself; before 1.19.3 the packet carries the SoundEvent directly.
        Object event = NativeProtocol.invokeIfPresent(holder, "value");
        Object location = soundLocation(event != null ? event : holder);
        return location == null ? null : location.toString();
    }

    // location() since 1.21.2, getLocation() before.
    private static Object soundLocation(Object event) {
        Object location = NativeProtocol.invokeIfPresent(event, "location");
        return location != null ? location : NativeProtocol.invokeIfPresent(event, "getLocation");
    }

    // Block-entity data (chests, signs, ...) follows the hidden state of its block.
    private boolean hideBlockEntityPacket(PlayerState state, World world, WorldSettings worldSettings, Object packet) {
        if (!worldSettings.terrainMaskingEnabled()) {
            return false;
        }
        int[] block = packetBlockPos(packet);
        return block != null && isHiddenBlock(state, world, worldSettings, block[0], block[1], block[2]);
    }

    // A block event (chest lid, block crack stage, ...) must not animate a block the viewer sees as fake stone.
    private boolean hideBlockEventPacket(PlayerState state, World world, WorldSettings worldSettings, Object packet) {
        if (worldSettings.terrainMaskingEnabled()) {
            int[] block = packetBlockPos(packet);
            if (block != null && isHiddenBlock(state, world, worldSettings, block[0], block[1], block[2])) {
                return true;
            }
        }
        return hideEffectPacket(state, world, packet);
    }

    // Name lists for the varargs readers, shared so no call allocates a new array.
    private static final String[] BLOCK_POS_FIELDS = {"pos", "position", "blockPos"};
    private static final String[] ORIGIN_FIELDS = {"center", "pos", "position"};
    private static final String[] SOUND_FIELDS = {"sound"};
    private static final String[] X_ACCESSORS = {"getX", "x"};
    private static final String[] Y_ACCESSORS = {"getY", "y"};
    private static final String[] Z_ACCESSORS = {"getZ", "z"};
    // Chunk positions are read field first.
    private static final String[] CHUNK_X_ACCESSORS = {"x", "getX"};
    private static final String[] CHUNK_Z_ACCESSORS = {"z", "getZ"};

    // The block position a packet carries in a pos/position/blockPos field, or null.
    private static int[] packetBlockPos(Object packet) {
        try {
            Object position = NativeProtocol.readFirstField(packet, BLOCK_POS_FIELDS);
            if (position == null) {
                return null;
            }
            Number x = NativeProtocol.readNumber(position, X_ACCESSORS);
            Number y = NativeProtocol.readNumber(position, Y_ACCESSORS);
            Number z = NativeProtocol.readNumber(position, Z_ACCESSORS);
            if (x == null || y == null || z == null) {
                return null;
            }
            return new int[]{x.intValue(), y.intValue(), z.intValue()};
        } catch (Throwable throwable) {
            return null;
        }
    }

    // The point a positional packet is about (sounds, particles, level events), or null.
    private static double[] packetPosition(Object packet) {
        try {
            Number x = NativeProtocol.readNumber(packet, X_ACCESSORS);
            Number y = NativeProtocol.readNumber(packet, Y_ACCESSORS);
            Number z = NativeProtocol.readNumber(packet, Z_ACCESSORS);
            if (x == null || y == null || z == null) {
                Object position = NativeProtocol.readFirstField(packet, ORIGIN_FIELDS);
                if (position == null) {
                    return null;
                }
                x = NativeProtocol.readNumber(position, X_ACCESSORS);
                y = NativeProtocol.readNumber(position, Y_ACCESSORS);
                z = NativeProtocol.readNumber(position, Z_ACCESSORS);
            }
            if (x == null || y == null || z == null) {
                return null;
            }
            return new double[]{x.doubleValue(), y.doubleValue(), z.doubleValue()};
        } catch (Throwable throwable) {
            return null;
        }
    }

    // Masks the chunk with per-column ceilings; earned cells stay real. Returns a private copy, or null.
    private Object maskChunkDataPacket(PlayerState state, World world, WorldSettings worldSettings, Object packet) {
        if (!worldSettings.terrainMaskingEnabled()) {
            return null;
        }
        int minY = world.getMinHeight();
        int sectionCount = (world.getMaxHeight() - minY) / 16;
        if (sectionCount <= 0) {
            return null;
        }
        int chunkX;
        int chunkZ;
        Object chunkData;
        try {
            chunkX = NativeProtocol.getInt(packet, "x");
            chunkZ = NativeProtocol.getInt(packet, "z");
            chunkData = NativeProtocol.get(packet, "chunkData");
        } catch (Throwable throwable) {
            return null;
        }
        Object masked = null;
        try {
            SurfaceHeights.ChunkCeilings ceilings = ceilingsForChunk(world, worldSettings, chunkX, chunkZ, chunkData);
            Object factory = NativeProtocol.palettedContainerFactoryRequired() ? palettedContainerFactory() : null;
            if (ceilings != null && (factory != null || !NativeProtocol.palettedContainerFactoryRequired())) {
                NativeProtocol.BlockVisibility visible = state.hasVisibleCellsInChunk(chunkX, chunkZ) ? visibilityFor(state) : null;
                masked = NativeProtocol.maskChunkData(packet, factory, sectionCount, minY, ceilings.values(), ceilings.oreValues(), y -> fakeBlockStateFor(worldSettings, y), chunkX, chunkZ, visible, NmsBlockReader::isSensitiveBlockState);
                if (masked != null) {
                    noteSentTops(world.getUID(), chunkX, chunkZ, ceilings.values(), ceilings.oreValues());
                }
            }
        } catch (RuntimeException exception) {
            masked = null;
        }
        if (masked == null) {
            state.knowColumn(chunkX, chunkZ, config.blockGrid().size());
        }
        return masked;
    }

    // Remembers the last earned cell for the column-ordered chunk mask. One instance per player is reused for every chunk packet:
    // a player's packets are written on that player's network thread, one at a time.
    private NativeProtocol.BlockVisibility visibilityFor(PlayerState state) {
        if (!state.hasVisibleCells()) {
            return null;
        }
        ChunkVisibility visibility = state.chunkVisibility;
        if (visibility == null) {
            visibility = state.chunkVisibility = new ChunkVisibility();
        }
        return visibility.reset(state, config.blockGrid().size());
    }

    // The chunk-mask visibility view of one player: the mask walks a chunk column by column, so the last cell is remembered and a
    // run of blocks costs one lookup.
    static final class ChunkVisibility implements NativeProtocol.BlockVisibility {
        private PlayerState state;
        private int gridSize;
        private int lastX = Integer.MIN_VALUE;
        private int lastZ = Integer.MIN_VALUE;
        private int lastCellX;
        private int lastCellZ;
        private int lastCellY = Integer.MIN_VALUE;
        private boolean lastVisible;

        ChunkVisibility reset(PlayerState state, int gridSize) {
            this.state = state;
            this.gridSize = gridSize;
            this.lastX = Integer.MIN_VALUE;
            this.lastZ = Integer.MIN_VALUE;
            this.lastCellY = Integer.MIN_VALUE;
            return this;
        }

        @Override
        public boolean isVisible(int x, int y, int z) {
            if (x != lastX || z != lastZ) {
                lastX = x;
                lastZ = z;
                lastCellX = Math.floorDiv(x, gridSize);
                lastCellZ = Math.floorDiv(z, gridSize);
                lastCellY = Integer.MIN_VALUE;
            }
            int cellY = Math.floorDiv(y, gridSize);
            if (cellY != lastCellY) {
                lastCellY = cellY;
                lastVisible = state.isCellVisible(lastCellX, cellY, lastCellZ, gridSize);
            }
            return lastVisible;
        }

        @Override
        public boolean anyInBox(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
            // One lookup per overlapped cell instead of one per block.
            for (int cellX = Math.floorDiv(minX, gridSize); cellX <= Math.floorDiv(maxX, gridSize); cellX++) {
                for (int cellZ = Math.floorDiv(minZ, gridSize); cellZ <= Math.floorDiv(maxZ, gridSize); cellZ++) {
                    for (int cellY = Math.floorDiv(minY, gridSize); cellY <= Math.floorDiv(maxY, gridSize); cellY++) {
                        if (state.isCellVisible(cellX, cellY, cellZ, gridSize)) {
                            return true;
                        }
                    }
                }
            }
            return false;
        }
    }

    // @return a startup-visible problem with chunk masking, or null
    public String chunkMaskingProblem() {
        String problem = NativeProtocol.chunkFormatProblem();
        if (problem != null) {
            return problem;
        }
        if (NativeProtocol.palettedContainerFactoryRequired() && palettedContainerFactory() == null) {
            return "the server's chunk container factory could not be created";
        }
        return null;
    }

    // @return a problem rewriting block updates per player, or null
    public String blockUpdateSupportProblem() {
        return NativeProtocol.blockUpdateFormatProblem();
    }

    // @return a problem reading positional effect packets, or null
    public String effectPositionSupportProblem() {
        return NativeProtocol.effectPositionSupportProblem();
    }

    // @return a problem looking inside entity-spawn bundles, or null
    public String bundleSupportProblem() {
        return NativeProtocol.bundleSupportProblem();
    }

    // Returns the per-column ceilings for a chunk packet, cached briefly because digging changes them.
    private SurfaceHeights.ChunkCeilings ceilingsForChunk(World world, WorldSettings worldSettings, int chunkX, int chunkZ, Object chunkData) {
        CeilingKey key = new CeilingKey(world.getUID(), chunkX, chunkZ);
        long now = System.nanoTime();
        CeilingEntry cached = ceilingCache.get(key);
        if (cached != null && cached.expiresAt() > now) {
            return new SurfaceHeights.ChunkCeilings(cached.ceilings(), cached.oreCeilings(), true);
        }
        SurfaceHeights.ChunkCeilings computed = SurfaceHeights.ceilingsForChunk(world, worldSettings, chunkX, chunkZ, chunkData);
        if (computed == null || computed.values() == null || computed.oreValues() == null) {
            return null;
        }
        // Never cache the flat fallback.
        if (computed.fromTerrain()) {
            if (ceilingCache.size() > MAX_CEILING_ENTRIES_PER_WORLD) {
                ceilingCache.values().removeIf(old -> old.expiresAt() <= now);
                if (ceilingCache.size() > MAX_CEILING_ENTRIES_PER_WORLD) {
                    ceilingCache.clear();
                }
            }
            CeilingEntry entry = newCeilingEntry(computed, now);
            ceilingCache.put(key, entry);
            storePointEntry(world.getUID(), chunkX, chunkZ, entry);
        }
        return computed;
    }

    private static CeilingEntry newCeilingEntry(SurfaceHeights.ChunkCeilings computed, long now) {
        int max = Integer.MIN_VALUE;
        for (int value : computed.oreValues()) {
            if (value > max) {
                max = value;
            }
        }
        return new CeilingEntry(computed.values(), computed.oreValues(), max, now + CEILING_CACHE_NANOS, now + CEILING_BOUND_NANOS);
    }

    private static long chunkKey(int chunkX, int chunkZ) {
        return ((long) chunkX << 32) ^ (chunkZ & 0xffffffffL);
    }

    void storePointEntry(UUID worldId, int chunkX, int chunkZ, CeilingEntry entry) {
        com.heonezen.raytrace.util.ConcurrentLongMap<CeilingEntry> perWorld = pointCeilings.computeIfAbsent(worldId, ignored -> new com.heonezen.raytrace.util.ConcurrentLongMap<>());
        if (perWorld.size() > MAX_CEILING_ENTRIES_PER_WORLD) {
            long now = System.nanoTime();
            // Entries past their few seconds are recomputed when asked anyway; dropping them (not only the minutes-old ones)
            // brings a crowded world well below the limit, so a busy server does not clear and recompute everything again and again.
            perWorld.removeIf(old -> old.expiresAt() <= now);
            if (perWorld.size() > MAX_CEILING_ENTRIES_PER_WORLD) {
                perWorld.clear();
            }
        }
        perWorld.put(chunkKey(chunkX, chunkZ), entry);
    }

    // The highest masked Y in a chunk if it is known (even from a while ago), otherwise MAX_VALUE.
    private int peekMaxHard(UUID worldId, int chunkX, int chunkZ) {
        com.heonezen.raytrace.util.ConcurrentLongMap<CeilingEntry> perWorld = pointCeilings.get(worldId);
        if (perWorld == null) {
            return Integer.MAX_VALUE;
        }
        CeilingEntry entry = perWorld.get(chunkKey(chunkX, chunkZ));
        return entry != null && entry.boundUntil() > System.nanoTime() ? entry.maxHard() : Integer.MAX_VALUE;
    }

    // Per-column ceilings of one chunk for point queries, computed on demand and shared by every viewer.
    private CeilingEntry pointEntry(World world, WorldSettings worldSettings, int chunkX, int chunkZ) {
        if (worldSettings.surfaceBuffer() < 0) {
            return null;
        }
        UUID worldId = world.getUID();
        com.heonezen.raytrace.util.ConcurrentLongMap<CeilingEntry> perWorld = pointCeilings.get(worldId);
        long now = System.nanoTime();
        if (perWorld != null) {
            CeilingEntry cached = perWorld.get(chunkKey(chunkX, chunkZ));
            if (cached != null && cached.expiresAt() > now) {
                return cached;
            }
        }
        SurfaceHeights.ChunkCeilings computed;
        try {
            computed = SurfaceHeights.ceilingsForChunk(world, worldSettings, chunkX, chunkZ, null);
        } catch (RuntimeException exception) {
            return null;
        }
        if (computed == null || !computed.fromTerrain()) {
            return null;
        }
        CeilingEntry entry = newCeilingEntry(computed, now);
        storePointEntry(worldId, chunkX, chunkZ, entry);
        return entry;
    }

    // The hard cutoff for one column: ores and containers below it need an earned cell.
    private int hardCeiling(World world, WorldSettings worldSettings, CeilingEntry entry, int x, int z) {
        int flat = Math.min(worldSettings.maskCeilingY(), world.getMaxHeight());
        if (entry == null) {
            return flat;
        }
        return Math.min(flat, entry.oreCeilings()[((x & 15) << 4) | (z & 15)]);
    }

    private int hardCeiling(World world, WorldSettings worldSettings, int x, int z) {
        return hardCeiling(world, worldSettings, pointEntry(world, worldSettings, x >> 4, z >> 4), x, z);
    }


    // The flat per-column ceiling of a world without per-column data (surface detection off, or a chunk whose height map is not
    // readable), reused between light updates. It matches what the chunk mask uses when it has no per-column entry.
    private volatile int[] flatCeilings;
    private volatile int flatCeilingY = Integer.MIN_VALUE;

    private int[] flatCeilings(WorldSettings worldSettings, World world) {
        int ceiling = Math.min(worldSettings.maskCeilingY(), world.getMaxHeight());
        int[] cached = flatCeilings;
        if (cached == null || flatCeilingY != ceiling) {
            cached = new int[256];
            java.util.Arrays.fill(cached, ceiling);
            flatCeilings = cached;
            flatCeilingY = ceiling;
        }
        return cached;
    }

    // The masking ceiling for one column, with the soil buffer applied.
    private int effectiveCeiling(World world, WorldSettings worldSettings, int x, int z) {
        int flat = Math.min(worldSettings.maskCeilingY(), world.getMaxHeight());
        CeilingEntry entry = pointEntry(world, worldSettings, x >> 4, z >> 4);
        if (entry == null) {
            return flat;
        }
        return Math.min(flat, entry.ceilings()[((x & 15) << 4) | (z & 15)]);
    }

    // Whether a block is below the hard cutoff and not earned.
    private boolean isHiddenBlock(PlayerState state, World world, WorldSettings worldSettings, int x, int y, int z) {
        if (y < world.getMinHeight() || y >= worldSettings.maskCeilingY()) {
            return false;
        }
        if (state.isBlockVisible(x, y, z, config.blockGrid().size())) {
            return false;
        }
        return y < liveHardCeiling(world, worldSettings, x, z);
    }

    // A valuable block (ore, chest, spawner ...) placed into a cell the viewer earned earlier, where the viewer cannot see it now:
    // shut in on all six sides, or behind another solid block on the line from the eye. An earned cell shows every change in it, so
    // without this, ore hidden in a cave the viewer once looked into - filled in since - would show through the stone. The cell is
    // taken back, so the rays reveal it again once it is really in view. Safe on the Netty thread (raw chunk reads only).
    private boolean isHiddenValuable(PlayerState state, World world, WorldSettings worldSettings, int x, int y, int z, Object newState) {
        if (newState == null || !NmsBlockReader.available() || !NmsBlockReader.isSensitiveBlockState(newState) || !state.hasEye()) {
            return false;
        }
        double nearX = x + 0.5 - state.eyeX();
        double nearY = y + 0.5 - state.eyeY();
        double nearZ = z + 0.5 - state.eyeZ();
        if (nearX * nearX + nearY * nearY + nearZ * nearZ <= NEAR_VALUABLE_DISTANCE_SQ) {
            return false;
        }
        if (y < world.getMinHeight() || y >= worldSettings.maskCeilingY() || y >= liveHardCeiling(world, worldSettings, x, z)) {
            return false;
        }
        boolean hidden = isEnclosed(world, x, y, z);
        if (!hidden) {
            // The block itself counts once on the line; anything more is a wall in between.
            hidden = BlockRay.countOccludingAuto(world, state.eyeX(), state.eyeY(), state.eyeZ(), x + 0.5, y + 0.5, z + 0.5, 2, null, 0, 0, true) >= 2;
        }
        if (hidden) {
            int size = config.blockGrid().size();
            state.forgetCell(Math.floorDiv(x, size), Math.floorDiv(y, size), Math.floorDiv(z, size), size);
        }
        return hidden;
    }

    // Whether all six neighbours of a block are solid (an unloaded neighbour counts as solid: nobody looks through it).
    private static boolean isEnclosed(World world, int x, int y, int z) {
        Object source = NmsBlockReader.chunkSource(world);
        for (int[] offset : FACE_NEIGHBOURS) {
            int nx = x + offset[0];
            int ny = y + offset[1];
            int nz = z + offset[2];
            if (ny < world.getMinHeight() || ny >= world.getMaxHeight()) {
                return false;
            }
            Object chunk = NmsBlockReader.chunkAt(source, nx >> 4, nz >> 4);
            if (chunk != null && !NmsBlockReader.isOccluding(chunk, nx & 15, ny, nz & 15)) {
                return false;
            }
        }
        return true;
    }

    // Per Netty thread: the column cutoffs of the section packet being masked.
    private static final ThreadLocal<long[]> SECTION_CEILINGS = ThreadLocal.withInitial(() -> new long[256]);

    private long liveCeilings(World world, WorldSettings worldSettings, int x, int z) {
        long live = SurfaceHeights.columnCeilings(world, worldSettings, x, z);
        com.heonezen.raytrace.util.ConcurrentLongMap<CeilingEntry> perWorld = pointCeilings.get(world.getUID());
        CeilingEntry cached = perWorld == null ? null : perWorld.get(chunkKey(x >> 4, z >> 4));
        if (cached != null && cached.oreCeilings()[((x & 15) << 4) | (z & 15)] != SurfaceHeights.hardOf(live)) {
            invalidateCeilings(world.getUID(), x >> 4, z >> 4);
        }
        return live;
    }

    int fakeTop(World world, int x, int z, long ceilings) {
        int fakeTop = Math.min(SurfaceHeights.soilOf(ceilings), SurfaceHeights.hardOf(ceilings));
        SentTops tops = sentTops(world.getUID(), x >> 4, z >> 4);
        return tops == null ? fakeTop : Math.min(fakeTop, tops.lowSoil[((x & 15) << 4) | (z & 15)]);
    }

    boolean masksUnearnedChange(PlayerState state, World world, int x, int y, int z, Object newState, long ceilings, boolean noteNear) {
        if (y >= SurfaceHeights.hardOf(ceilings)) {
            return false;
        }
        if (y >= fakeTop(world, x, z, ceilings) && !NmsBlockReader.isSensitiveBlockState(newState)) {
            return false;
        }
        if (noteNear && state.hasEye()) {
            double dx = x + 0.5 - state.eyeX();
            double dy = y + 0.5 - state.eyeY();
            double dz = z + 0.5 - state.eyeZ();
            if (dx * dx + dy * dy + dz * dz <= RECHECK_DISTANCE_SQ) {
                state.noteHiddenChange(x, y, z);
            }
        }
        return true;
    }

    // The hard cutoff of a column from its live height map. A block change is judged against the ground as it is now, never a
    // cached height: a pit dug out or filled in a moment ago would otherwise be masked by the old surface, and the reveal, which
    // uses the new one, would never send those blocks back. A cached entry that disagrees is dropped, so the scans follow too.
    private int liveHardCeiling(World world, WorldSettings worldSettings, int x, int z) {
        int live = SurfaceHeights.hardCeiling(world, worldSettings, x, z);
        com.heonezen.raytrace.util.ConcurrentLongMap<CeilingEntry> perWorld = pointCeilings.get(world.getUID());
        CeilingEntry cached = perWorld == null ? null : perWorld.get(chunkKey(x >> 4, z >> 4));
        if (cached != null && cached.oreCeilings()[((x & 15) << 4) | (z & 15)] != live) {
            invalidateCeilings(world.getUID(), x >> 4, z >> 4);
        }
        return live;
    }

    // Drops a chunk's cached ceilings, so the next decision about it reads the terrain again.
    private void invalidateCeilings(UUID worldId, int chunkX, int chunkZ) {
        ceilingCache.remove(new CeilingKey(worldId, chunkX, chunkZ));
        com.heonezen.raytrace.util.ConcurrentLongMap<CeilingEntry> perWorld = pointCeilings.get(worldId);
        if (perWorld != null) {
            perWorld.remove(chunkKey(chunkX, chunkZ));
        }
    }

    // Returns (and caches) the server's own chunk container factory.
    public Object palettedContainerFactory() {
        Object cached = palettedContainerFactory;
        if (cached != null) {
            return cached;
        }
        try {
            Object server = Bukkit.getServer();
            if (server == null) {
                return null;
            }
            Class<?> registryAccessClass = Mappings.forName("net.minecraft.core.RegistryAccess");
            Object minecraftServer = NativeProtocol.invoke(server, "getServer");
            Object registryAccess = NativeProtocol.invoke(minecraftServer, "registryAccess");
            Class<?> factoryClass = Mappings.forName("net.minecraft.world.level.chunk.PalettedContainerFactory");
            Object factory = NativeProtocol.invokeStatic(factoryClass, "create", new Class<?>[]{registryAccessClass}, new Object[]{registryAccess});
            palettedContainerFactory = factory;
            return factory;
        } catch (Throwable throwable) {
            plugin.getLogger().fine("Raytrace could not reach the server's chunk container factory: " + throwable);
            return null;
        }
    }

    // Returns (and caches) the server block state for the fake block at this Y.
    private Object fakeBlockStateFor(WorldSettings worldSettings, int y) {
        Material material = worldSettings.fakeBlockFor(y);
        if (material == null) {
            return null;
        }
        Object cached = fakeStateCache.get(material);
        if (cached != null) {
            return cached;
        }
        Object state = null;
        try {
            // CraftBlockData#getState is the server's own state for this material on every version.
            org.bukkit.block.data.BlockData data = material.createBlockData();
            state = Mappings.method(data.getClass(), "getState").invoke(data);
        } catch (Throwable throwable) {
            try {
                Object block = NativeProtocol.staticField("net.minecraft.world.level.block.Blocks", material.name());
                state = block == null ? null : Mappings.method(block.getClass(), "defaultBlockState").invoke(block);
            } catch (Throwable ignored) {
                // stays null
            }
        }
        if (state != null) {
            fakeStateCache.put(material, state);
        }
        return state;
    }


    // Whether the block changes sent to this viewer are noted for its entity verdicts.
    private static boolean notesOcclusion(PlayerState state, WorldSettings worldSettings) {
        return worldSettings.hidesAnyEntity() && state.hasEye();
    }

    // A block change that may open or close the line of sight to an entity (any thread). Beyond the entity scan box no sight line
    // of a judged entity can run.
    private void noteOcclusionChange(PlayerState state, int x, int y, int z) {
        double reach = config.entityGrid().scanRadiusBlocks() + 1.0;
        if (Math.abs(x + 0.5 - state.eyeX()) <= reach && Math.abs(y + 0.5 - state.eyeY()) <= reach && Math.abs(z + 0.5 - state.eyeZ()) <= reach) {
            state.noteOcclusionChange(x, y, z);
        }
    }

    // The same for the changes of one section: more than are kept one by one make every verdict stale.
    private void noteSectionOcclusionChanges(PlayerState state, int baseX, int baseY, int baseZ, short[] positions) {
        // No block of the section is more than 8 blocks from its middle along an axis.
        double reach = config.entityGrid().scanRadiusBlocks() + 9.0;
        if (Math.abs(baseX + 8 - state.eyeX()) > reach || Math.abs(baseY + 8 - state.eyeY()) > reach || Math.abs(baseZ + 8 - state.eyeZ()) > reach) {
            return;
        }
        if (positions.length > PlayerState.OCCLUSION_CHANGES_MAX) {
            state.noteManyOcclusionChanges();
            return;
        }
        for (short packed : positions) {
            noteOcclusionChange(state, baseX + ((packed >> 8) & 15), baseY + (packed & 15), baseZ + ((packed >> 4) & 15));
        }
    }

    // Masks one block change into a private packet; never mutates the shared original.
    private Object maskBlockUpdatePacket(PlayerState state, World world, WorldSettings worldSettings, Object packet) {
        boolean noteOcclusion = notesOcclusion(state, worldSettings);
        if (!worldSettings.terrainMaskingEnabled() && !noteOcclusion) {
            return packet;
        }
        try {
            Object position = NativeProtocol.get(packet, "pos");
            int x = NativeProtocol.getInt(position, "x");
            int y = NativeProtocol.getInt(position, "y");
            int z = NativeProtocol.getInt(position, "z");
            if (noteOcclusion) {
                noteOcclusionChange(state, x, y, z);
            }
            if (!worldSettings.terrainMaskingEnabled() || y < world.getMinHeight() || y >= worldSettings.maskCeilingY()) {
                return packet;
            }
            Object newState = NativeProtocol.get(packet, "blockState");
            boolean hidden;
            if (state.isBlockVisible(x, y, z, config.blockGrid().size())) {
                // An earned cell: only a valuable block placed out of sight is held back.
                hidden = isHiddenValuable(state, world, worldSettings, x, y, z, newState);
            } else {
                hidden = masksUnearnedChange(state, world, x, y, z, newState, liveCeilings(world, worldSettings, x, z), true);
            }
            if (!hidden) {
                return packet;
            }
            Object fakeState = fakeBlockStateFor(worldSettings, y);
            if (fakeState == null) {
                // Without a fake state, drop the change: the client keeps its fake terrain.
                return null;
            }
            Object copy = NativeProtocol.copyBlockUpdate(packet, fakeState);
            if (copy == null) {
                reportBlockCopyFailure();
            }
            return copy;
        } catch (Throwable throwable) {
            reportBlockReadFailure(throwable);
            return packet;
        }
    }

    // The same for the batched block change (pistons, fluids, ...).
    private Object maskSectionBlocksUpdatePacket(PlayerState state, World world, WorldSettings worldSettings, Object packet) {
        boolean noteOcclusion = notesOcclusion(state, worldSettings);
        if (!worldSettings.terrainMaskingEnabled() && !noteOcclusion) {
            return packet;
        }
        try {
            Object sectionPos = NativeProtocol.get(packet, "sectionPos");
            Object positionsObject = NativeProtocol.get(packet, "positions");
            Object statesObject = NativeProtocol.get(packet, "states");
            if (!(positionsObject instanceof short[] positions) || !(statesObject instanceof Object[] states)) {
                return packet;
            }
            int baseX = (int) NativeProtocol.invoke(sectionPos, "minBlockX");
            int baseY = (int) NativeProtocol.invoke(sectionPos, "minBlockY");
            int baseZ = (int) NativeProtocol.invoke(sectionPos, "minBlockZ");
            if (noteOcclusion) {
                noteSectionOcclusionChanges(state, baseX, baseY, baseZ, positions);
            }
            if (!worldSettings.terrainMaskingEnabled() || baseY >= worldSettings.maskCeilingY()) {
                // The whole section is above the masked range.
                return packet;
            }
            Object[] replacements = null;
            // The live cutoff of each of the section's 256 columns, read once per packet (a reused per-thread buffer).
            long[] columnCeilings = SECTION_CEILINGS.get();
            Arrays.fill(columnCeilings, Long.MIN_VALUE);
            int minY = world.getMinHeight();
            int maskCeiling = worldSettings.maskCeilingY();
            int gridSize = config.blockGrid().size();
            for (int i = 0; i < positions.length && i < states.length; i++) {
                // The server packs a section-relative position as (x << 8) | (z << 4) | y.
                short packed = positions[i];
                int x = baseX + ((packed >> 8) & 15);
                int y = baseY + (packed & 15);
                int z = baseZ + ((packed >> 4) & 15);
                if (y < minY || y >= maskCeiling) {
                    continue;
                }
                if (state.isBlockVisible(x, y, z, gridSize)) {
                    // An earned cell: only a valuable block placed out of sight is held back.
                    if (!isHiddenValuable(state, world, worldSettings, x, y, z, states[i])) {
                        continue;
                    }
                } else {
                    int column = (packed >> 4) & 0xFF;
                    long ceilings = columnCeilings[column];
                    if (ceilings == Long.MIN_VALUE) {
                        ceilings = liveCeilings(world, worldSettings, x, z);
                        columnCeilings[column] = ceilings;
                    }
                    if (!masksUnearnedChange(state, world, x, y, z, states[i], ceilings, true)) {
                        continue;
                    }
                }
                Object fakeState = fakeBlockStateFor(worldSettings, y);
                if (fakeState == null) {
                    // Never send a half-masked update: drop it, the client keeps its fake terrain.
                    return null;
                }
                if (replacements == null) {
                    replacements = new Object[positions.length];
                }
                // The packet writes each entry from BlockState#getId, so replacing the state object is enough - no short id has to be encoded by hand.
                replacements[i] = fakeState;
            }
            if (replacements == null) {
                return packet;
            }
            Object copy = NativeProtocol.copySectionBlocksUpdate(packet, positions, states, replacements);
            if (copy == null) {
                reportBlockCopyFailure();
            }
            return copy;
        } catch (Throwable throwable) {
            reportBlockReadFailure(throwable);
            return packet;
        }
    }

    private final AtomicBoolean loggedFirstBlockReadFailure = new AtomicBoolean();

    // A block change that cannot be read is passed on unchanged (dropping it would desync the client), so it is reported.
    private void reportBlockReadFailure(Throwable throwable) {
        if (loggedFirstBlockReadFailure.compareAndSet(false, true)) {
            plugin.getLogger().warning("Raytrace could not read a block-change packet, so it was sent unmasked; hidden blocks changed this way may be visible. This server version needs a compatibility fix. (" + throwable + "; further occurrences are not logged.)");
        }
    }

    // Reports the first failure to build a per-player copy of a shared block-change packet.
    private void reportBlockCopyFailure() {
        if (loggedFirstBlockCopyFailure.compareAndSet(false, true)) {
            plugin.getLogger().warning("Raytrace could not build a per-player block-change packet; the affected update was dropped to avoid exposing hidden blocks. The protection still runs, but this server version needs a compatibility fix. (Further occurrences are not logged.)");
        }
    }

    // Whether an effect at this point should be hidden: inside masked terrain or behind a wall.
    private boolean isEffectHidden(PlayerState state, World world, WorldSettings worldSettings, double x, double y, double z) {
        if (!state.hasEye()) {
            return false;
        }
        double ex = state.eyeX();
        double ey = state.eyeY();
        double ez = state.eyeZ();
        double dx = ex - x;
        double dy = ey - y;
        double dz = ez - z;
        if (dx * dx + dy * dy + dz * dz < 4.0) {
            // Right next to the viewer: nothing can be in between.
            return false;
        }
        if (isHiddenPoint(state, world, worldSettings, x, y, z)) {
            return true;
        }
        int threshold = config.entityGrid().occlusionBlocks();
        try {
            // Runs on the Netty thread, so only direct server reads, never tick-thread Bukkit access.
            return BlockRay.countOccludingAuto(world, ex, ey, ez, x, y, z, threshold, null, 0, 0, true) >= threshold;
        } catch (RuntimeException exception) {
            return false;
        }
    }

    // Whether a sound is both far away and blocked by enough terrain that the viewer should not hear it.
    private boolean isFarAndOccluded(PlayerState state, World world, double x, double y, double z) {
        if (!state.hasEye()) {
            return false;
        }
        double ex = state.eyeX();
        double ey = state.eyeY();
        double ez = state.eyeZ();
        double dx = ex - x;
        double dy = ey - y;
        double dz = ez - z;
        double far = config.farSoundDistance();
        if (dx * dx + dy * dy + dz * dz < far * far) {
            return false;
        }
        int threshold = config.entityGrid().occlusionBlocks();
        try {
            return BlockRay.countOccludingAuto(world, ex, ey, ez, x, y, z, threshold, null, 0, 0, true) >= threshold;
        } catch (RuntimeException exception) {
            return false;
        }
    }

    // Whether this point is hidden terrain for the viewer, using the real per-column ceiling rather than the flat configured one.
    private boolean isHiddenPoint(PlayerState state, World world, WorldSettings worldSettings, double x, double y, double z) {
        if (!worldSettings.terrainMaskingEnabled()) {
            return false;
        }
        int blockX = BlockRay.floor(x);
        int blockY = BlockRay.floor(y);
        int blockZ = BlockRay.floor(z);
        if (blockY < world.getMinHeight() || blockY >= worldSettings.maskCeilingY()) {
            return false;
        }
        if (state.isBlockVisible(blockX, blockY, blockZ, config.blockGrid().size())) {
            return false;
        }
        return blockY < effectiveCeiling(world, worldSettings, blockX, blockZ);
    }

    // Whether an entity stands in terrain this viewer has not revealed.
    private boolean isEntityInHiddenTerrain(PlayerState state, World world, WorldSettings worldSettings, double x, double y, double z) {
        try {
            return isHiddenPoint(state, world, worldSettings, x, y, z);
        } catch (RuntimeException exception) {
            return false;
        }
    }

    // Whether every sample point on the entity silhouette is blocked.
    boolean isEntityOccluded(PlayerState state, World world, WorldSettings worldSettings, double ex, double ey, double ez, double baseX, double baseY, double baseZ, double width, double height, int threshold, boolean packetThread) {
        width = Math.max(0.2, width);
        height = Math.max(0.2, height);
        double centerX = baseX;
        double centerY = baseY + height / 2.0;
        double centerZ = baseZ;

        // One probe for all sample rays of this entity.
        MaskProbe probe;
        if (packetThread) {
            probe = new MaskProbe(state, world, worldSettings, config.blockGrid().size());
        } else if (state.entityProbe == null) {
            probe = state.entityProbe = new MaskProbe(state, world, worldSettings, config.blockGrid().size());
        } else {
            probe = state.entityProbe.reset(state, world, worldSettings, config.blockGrid().size());
        }
        // The centre ray settles the common "plainly visible" case immediately.
        if (!isPointHidden(probe, ex, ey, ez, centerX, centerY, centerZ, threshold, packetThread)) {
            return false;
        }

        double dx = centerX - ex;
        double dz = centerZ - ez;
        double horizontalLength = Math.sqrt(dx * dx + dz * dz);
        double perpX = horizontalLength < 1.0e-4 ? 1.0 : -dz / horizontalLength;
        double perpZ = horizontalLength < 1.0e-4 ? 0.0 : dx / horizontalLength;
        int samples = Math.max(1, Math.min(16, config.entityGrid().size()));

        for (int ix = 0; ix < samples; ix++) {
            double t = samples == 1 ? 0.0 : (ix / (double) (samples - 1)) - 0.5;
            double sampleX = centerX + perpX * width * t;
            double sampleZ = centerZ + perpZ * width * t;
            for (int iy = 0; iy < samples; iy++) {
                double v = samples == 1 ? 0.5 : iy / (double) (samples - 1);
                double sampleY = baseY + height * v;
                if (!isPointHidden(probe, ex, ey, ez, sampleX, sampleY, sampleZ, threshold, packetThread)) {
                    return false;
                }
            }
        }
        return true;
    }

    // Blocked by a real wall or by terrain this viewer still sees as fake stone.
    private boolean isPointHidden(MaskProbe probe, double ex, double ey, double ez, double tx, double ty, double tz, int threshold, boolean packetThread) {
        WorldSettings worldSettings = probe.worldSettings;
        int maskCeilingY = worldSettings.maskCeilingY();
        if (!worldSettings.terrainMaskingEnabled() || maskCeilingY == Integer.MIN_VALUE || Math.min(ey, ty) >= maskCeilingY) {
            return BlockRay.countOccludingAuto(probe.world, ex, ey, ez, tx, ty, tz, threshold, null, 0, ENTITY_CORNER_SKIPS, packetThread) >= threshold;
        }
        probe.masked = false;
        int count = BlockRay.countOccludingAuto(probe.world, ex, ey, ez, tx, ty, tz, threshold, probe, probe.gridSize, ENTITY_CORNER_SKIPS, packetThread);
        return count >= threshold || probe.masked;
    }

    // Stops a sight line at the first block of terrain the viewer still sees as fake.
    final class MaskProbe implements BlockRay.CellVisitor {
        PlayerState state;
        World world;
        WorldSettings worldSettings;
        int gridSize;
        int maskCeilingY;
        boolean surfaceDisabled;
        // This world's chunk bounds, looked up once for every ray of the entity.
        com.heonezen.raytrace.util.ConcurrentLongMap<CeilingEntry> bounds;
        long now;
        // The chunk asked last and its per-column ceilings: consecutive blocks usually stay in the same chunk.
        long lastChunk;
        CeilingEntry lastEntry;
        // The cell asked last and whether the viewer earned it.
        int lastCellX;
        int lastCellY;
        int lastCellZ;
        boolean lastCellVisible;
        boolean masked;

        MaskProbe(PlayerState state, World world, WorldSettings worldSettings, int gridSize) {
            reset(state, world, worldSettings, gridSize);
        }

        MaskProbe reset(PlayerState state, World world, WorldSettings worldSettings, int gridSize) {
            this.state = state;
            this.world = world;
            this.worldSettings = worldSettings;
            this.gridSize = gridSize;
            this.maskCeilingY = worldSettings.maskCeilingY();
            this.surfaceDisabled = worldSettings.surfaceBuffer() < 0;
            this.bounds = pointCeilings.get(world.getUID());
            this.now = System.nanoTime();
            this.lastChunk = Long.MIN_VALUE;
            this.lastEntry = null;
            this.lastCellX = Integer.MIN_VALUE;
            this.lastCellY = Integer.MIN_VALUE;
            this.lastCellZ = Integer.MIN_VALUE;
            this.lastCellVisible = false;
            this.masked = false;
            return this;
        }

        private CeilingEntry entry(int chunkX, int chunkZ) {
            long key = chunkKey(chunkX, chunkZ);
            if (key != lastChunk) {
                CeilingEntry cached = bounds == null ? null : bounds.get(key);
                if (cached == null || cached.expiresAt() <= now) {
                    CeilingEntry fresh = pointEntry(world, worldSettings, chunkX, chunkZ);
                    if (fresh != null) {
                        cached = fresh;
                        bounds = pointCeilings.get(world.getUID());
                    } else if (cached != null && cached.boundUntil() <= now) {
                        cached = null;
                    }
                }
                lastEntry = cached;
                lastChunk = key;
            }
            return lastEntry;
        }

        @Override
        public boolean perBlock() {
            return true;
        }

        @Override
        public boolean visitBlock(int x, int y, int z) {
            if (y >= maskCeilingY) {
                return true;
            }
            int cellX = Math.floorDiv(x, gridSize);
            int cellY = Math.floorDiv(y, gridSize);
            int cellZ = Math.floorDiv(z, gridSize);
            if (cellX != lastCellX || cellY != lastCellY || cellZ != lastCellZ) {
                lastCellX = cellX;
                lastCellY = cellY;
                lastCellZ = cellZ;
                lastCellVisible = state.isCellVisible(cellX, cellY, cellZ, gridSize);
            }
            if (lastCellVisible) {
                return true;
            }
            if (surfaceDisabled) {
                masked = true;
                return false;
            }
            CeilingEntry entry = entry(x >> 4, z >> 4);
            if (entry == null) {
                // Unloaded or unreadable heightmap: chunk masking falls back to flat maskCeilingY (fail-closed).
                masked = true;
                return false;
            }
            if (y >= entry.maxHard()) {
                return true;
            }
            int ceiling = entry.ceilings()[((x & 15) << 4) | (z & 15)];
            if (y < Math.min(maskCeilingY, ceiling)) {
                masked = true;
                return false;
            }
            return true;
        }

        @Override
        public boolean visit(int cellX, int cellY, int cellZ) {
            return true;
        }
    }

    // Whether this Bukkit entity could be hidden at all in this world (a cheap pre-filter).
    private static boolean isCandidate(Entity entity, WorldSettings worldSettings) {
        return worldSettings.hides(BUKKIT_KINDS.get(entity.getClass()));
    }

    // Hides entities the viewer cannot see and re-introduces the ones that became visible.
    private void refreshEntityVisibility(Player player, PlayerState state, WorldSettings worldSettings, World world, Location eye) {
        if (!worldSettings.hidesAnyEntity()) {
            if (state.hasHiddenEntities()) {
                // The world stopped hiding entities (config reload): hand them back.
                revealHiddenEntities(player, state);
            }
            return;
        }
        // Every tick, so the changes never pile up past what is kept; it only marks verdicts, the scan below traces them.
        state.applyOcclusionChanges();
        GridSettings.EntityGrid entityGrid = config.entityGrid();
        // A pass over the nearby entities that ran out of time carries on next tick; a new pass starts only when one is due.
        long available = entityBudget.available(entityGrid.maxScanMicrosPerTick() * 1_000L);
        if (available < MIN_SCAN_NANOS) {
            return;
        }
        boolean continuing = state.entityPass() != null;
        if (!continuing && !state.shouldRefreshEntityScan(entityGrid.scanIntervalTicks())) {
            return;
        }
        long started = System.nanoTime();
        try {
            runEntityScan(player, state, worldSettings, world, eye, entityGrid, started + Math.min(entityGrid.maxScanMicros() * 1_000L, available));
        } finally {
            entityBudget.spend(System.nanoTime() - started);
        }
    }

    private void runEntityScan(Player player, PlayerState state, WorldSettings worldSettings, World world, Location eye, GridSettings.EntityGrid entityGrid, long deadline) {
        double radius = entityGrid.scanRadiusBlocks();
        if (state.entityPass() == null) {
            Collection<Entity> nearby;
            try {
                nearby = world.getNearbyEntities(eye, radius, radius, radius, entity -> entity != player && isCandidate(entity, worldSettings));
            } catch (RuntimeException exception) {
                if (loggedFirstNearbyFailure.compareAndSet(false, true)) {
                    plugin.getLogger().log(Level.WARNING, "Failed to list nearby entities for " + player.getName() + " (further occurrences are not logged); entity hiding is paused for that scan", exception);
                }
                return;
            }
            // The server hands out a fresh list each call, so it is kept as it is instead of being copied.
            state.startEntityPass(nearby instanceof List<Entity> list ? list : new ArrayList<>(nearby), state.beginEntityScan());
        }
        List<Entity> pass = state.entityPass();
        int scanId = state.entityPassId();
        int index = state.entityPassIndex();
        long tick = state.tickCounter();
        int cellVersion = state.cellVersion();
        double ex = eye.getX();
        double ey = eye.getY();
        double ez = eye.getZ();
        int threshold = entityGrid.occlusionBlocks();
        // The viewer's vehicle and passengers always stay visible, or the mount would break.
        Entity viewerVehicle = player.getVehicle();
        int vehicleId = viewerVehicle == null ? -1 : viewerVehicle.getEntityId();
        List<Entity> viewerPassengers = player.getPassengers();

        int first = index;
        for (; index < pass.size(); index++) {
            if (index > first && System.nanoTime() > deadline) {
                // Out of time: the rest of this pass waits for the next tick.
                state.setEntityPassIndex(index);
                return;
            }
            Entity entity = pass.get(index);
            try {
                judgeEntity(player, state, worldSettings, world, entity, ex, ey, ez, threshold, vehicleId, viewerPassengers, scanId, tick, cellVersion);
            } catch (RuntimeException exception) {
                // One entity that cannot be judged is skipped; it must not stall the pass (it would fail again every tick).
                if (loggedFirstEntityFailure.compareAndSet(false, true)) {
                    plugin.getLogger().log(Level.WARNING, "Raytrace could not judge an entity for " + player.getName() + "; it was skipped (further occurrences are not logged)", exception);
                }
            }
        }

        state.finishEntityPass();
        sweepUnjudgedHidden(player, state, worldSettings, world, ex, ey, ez, radius, scanId);
        state.endEntityScan(scanId);
    }

    private final AtomicBoolean loggedFirstEntityFailure = new AtomicBoolean();

    // One entity of the pass: decide hidden or visible and apply it.
    private void judgeEntity(Player player, PlayerState state, WorldSettings worldSettings, World world, Entity entity, double ex, double ey, double ez, int threshold, int vehicleId, List<Entity> viewerPassengers, int scanId, long tick, int cellVersion) {
        if (entity != null) {
            EntitySnapshot snapshot = EntitySnapshot.read(entity);
            if (snapshot == null || !snapshot.valid() || !worldSettings.hides(snapshot.kind())) {
                return;
            }
            int entityId = snapshot.entityId();
            // The viewer's own projectiles are known from their spawn packets: asking the entity for its shooter is not allowed off its region on Folia.
            boolean attached = entityId == vehicleId || containsEntityId(viewerPassengers, entityId) || state.isOwnProjectile(entityId);
            PlayerState.EntityCheck check = state.entityCheck(entityId);
            boolean shouldHide;
            boolean terrainHidden;
            if (!attached && check != null && isVerdictFresh(check, ex, ey, ez, snapshot, cellVersion, tick)) {
                shouldHide = check.hidden;
            } else if (attached) {
                shouldHide = false;
                if (check == null) {
                    check = state.newEntityCheck(entityId);
                }
                check.hidden = false;
                check.hiddenTerrain = false;
                // Re-judged from scratch once the viewer dismounts.
                check.cellVersion = cellVersion - 1;
            } else {
                try {
                    terrainHidden = isEntityInHiddenTerrain(state, world, worldSettings, snapshot.x(), snapshot.y(), snapshot.z());
                    boolean occluded = !terrainHidden && isEntityOccluded(state, world, worldSettings, ex, ey, ez, snapshot.x(), snapshot.y(), snapshot.z(), snapshot.width(), snapshot.height(), threshold, false);
                    shouldHide = terrainHidden || occluded;
                } catch (RuntimeException exception) {
                    if (loggedFirstOcclusionFailure.compareAndSet(false, true)) {
                        plugin.getLogger().log(Level.WARNING, "Entity occlusion check failed at least once (further occurrences are not logged) - the affected entity is left visible for now", exception);
                    }
                    shouldHide = false;
                    terrainHidden = false;
                }
                if (check == null) {
                    check = state.newEntityCheck(entityId);
                }
                check.eyeX = ex;
                check.eyeY = ey;
                check.eyeZ = ez;
                check.x = snapshot.x();
                check.y = snapshot.y();
                check.z = snapshot.z();
                // As isEntityOccluded sizes it.
                check.reach = Math.max(0.2, Math.max(snapshot.width(), snapshot.height()));
                check.cellVersion = cellVersion;
                check.tick = tick;
                check.hidden = shouldHide;
                check.hiddenTerrain = terrainHidden;
            }
            check.scanId = scanId;

            boolean hidden = state.isEntityHidden(entityId);
            if (shouldHide) {
                if (!hidden) {
                    if (check.hiddenTerrain) {
                        // Underground / in hidden terrain: the player never legitimately saw this entity, so there is nothing to keep steady - hide at once.
                        hideVisibleEntity(state, snapshot);
                        check.hiddenSinceTick = -1L;
                    } else {
                        // Behind a wall: hide only after it stayed occluded for ENTITY_HIDE_DELAY_TICKS.
                        if (check.hiddenSinceTick < 0L) {
                            check.hiddenSinceTick = tick;
                        }
                        if (tick - check.hiddenSinceTick >= ENTITY_HIDE_DELAY_TICKS) {
                            hideVisibleEntity(state, snapshot);
                            check.hiddenSinceTick = -1L;
                        }
                    }
                }
                // Already hidden and still hidden: nothing to do.
            } else {
                // Visible again: cancel any pending hide.
                check.hiddenSinceTick = -1L;
                if (hidden) {
                    revealEntity(player, state, entityId);
                }
            }
        }
    }

    // Hidden entities this pass did not judge: gone, beyond the scan radius, or spawned after the pass took its list.
    private void sweepUnjudgedHidden(Player player, PlayerState state, WorldSettings worldSettings, World world, double ex, double ey, double ez, double radius, int scanId) {
        if (!state.hasHiddenEntities()) {
            return;
        }
        Object worldLevel = NmsBlockReader.levelOf(world);
        for (PlayerState.HiddenEntity entry : state.hiddenEntities()) {
            PlayerState.EntityCheck check = state.entityCheck(entry.id);
            if (check != null && check.scanId == scanId) {
                continue;
            }
            if (entry.uuid == null) {
                // A legacy orb has no UUID; the server still tracks it, so replay its kept spawn.
                revealEntity(player, state, entry.id);
                continue;
            }
            Entity entity = Bukkit.getEntity(entry.uuid);
            if (entity == null) {
                state.unhideEntity(entry.id);
                continue;
            }
            // Raw reads only: on Folia this entity may belong to another region, where the Bukkit getters throw.
            EntitySnapshot where = EntitySnapshot.read(entity);
            boolean here = where != null && where.valid() && worldLevel != null && EntitySnapshot.levelOf(entity) == worldLevel;
            if (here && Math.abs(where.x() - ex) <= radius && Math.abs(where.y() - ey) <= radius && Math.abs(where.z() - ez) <= radius) {
                // Within the scan box but not in this pass's list (it arrived after the list was taken): the next pass judges it.
                continue;
            }
            if (here && isEntityInHiddenTerrain(state, world, worldSettings, where.x(), where.y(), where.z())) {
                // Still alive outside the scan radius but underground in unrevealed terrain: keep it hidden.
                continue;
            }
            // Alive but outside the managed radius: do not withhold it forever.
            revealEntity(player, state, entry.id);
        }
    }

    private static boolean containsEntityId(List<Entity> entities, int entityId) {
        for (int i = 0, size = entities.size(); i < size; i++) {
            if (entities.get(i).getEntityId() == entityId) {
                return true;
            }
        }
        return false;
    }

    private static boolean isVerdictFresh(PlayerState.EntityCheck check, double ex, double ey, double ez, EntitySnapshot snapshot, int cellVersion, long tick) {
        if (check.cellVersion != cellVersion || tick - check.tick >= ENTITY_VERDICT_MAX_AGE_TICKS) {
            return false;
        }
        double vx = ex - check.eyeX;
        double vy = ey - check.eyeY;
        double vz = ez - check.eyeZ;
        if (vx * vx + vy * vy + vz * vz > ENTITY_VERDICT_MOVE_SQ) {
            return false;
        }
        double mx = snapshot.x() - check.x;
        double my = snapshot.y() - check.y;
        double mz = snapshot.z() - check.z;
        return mx * mx + my * my + mz * mz <= ENTITY_VERDICT_MOVE_SQ;
    }

    // Takes an entity the client currently knows away from it.
    private void hideVisibleEntity(PlayerState state, EntitySnapshot snapshot) {
        int entityId = snapshot.entityId();
        // Mark it hidden before the destroy goes out, so every later packet about it is dropped.
        state.hideEntity(entityId, snapshot.uuid(), state.takeSpawn(entityId));
        Object packet = NativeProtocol.newRemoveEntities(entityId);
        if (packet == null) {
            if (loggedFirstTrackerFailure.compareAndSet(false, true)) {
                plugin.getLogger().warning("Raytrace could not build a remove-entity packet; entities cannot be hidden after they were shown on this server version.");
            }
            return;
        }
        sendDirect(state, packet);
    }

    // Hands a hidden entity back to the client.
    private void revealEntity(Player player, PlayerState state, int entityId) {
        PlayerState.HiddenEntity entry = state.unhideEntity(entityId);
        if (entry == null) {
            return;
        }
        state.markRevealed(entityId);
        introduceEntity(player, state, entry);
    }

    // Makes the client learn about an entity again: through the tracker, or the kept spawn as a fallback.
    private void introduceEntity(Player player, PlayerState state, PlayerState.HiddenEntity entry) {
        if (entry.uuid != null && repairViaTracker(player, entry.uuid)) {
            return;
        }
        replaySpawn(state, entry);
    }

    private void replaySpawn(PlayerState state, PlayerState.HiddenEntity entry) {
        if (entry.spawnPacket != null) {
            sendDirect(state, entry.spawnPacket);
            // Sent past this plugin's own handler, so it is recorded here, and kept for the next time the entity comes back.
            state.rememberSpawn(entry.id, entry.spawnPacket);
            if (entry.uuid != null) {
                state.noteClientSpawn(entry.id, entry.uuid);
            }
        }
    }

    // Asks the tracker to send the entity afresh without toggling Bukkit visibility (which fires events, touches hiddenEntities
    // and flickers the tab list). Falls back to hideEntity/showEntity only when the direct tracker is unavailable.
    private boolean repairViaTracker(Player viewer, UUID uuid) {
        Entity entity = regionOwnedEntity(uuid);
        if (entity == null) {
            return false;
        }
        return repairViaTracker(viewer, entity, true);
    }

    boolean repairViaTracker(Player viewer, Entity entity) {
        return repairViaTracker(viewer, entity, true);
    }

    boolean repairViaTracker(Player viewer, Entity entity, boolean logFailure) {
        if (!viewer.canSee(entity)) {
            // Another plugin hid this entity from the viewer: do not bypass it with Tracker or replaySpawn.
            return true;
        }
        Object viewerHandle = EntitySnapshot.handleOf(viewer);
        Object entityHandle = EntitySnapshot.handleOf(entity);
        String problem = Tracker.resend(viewerHandle, entityHandle, entity.getEntityId());
        if (problem == null) {
            return true;
        }
        if (logFailure && loggedFirstTrackerFailure.compareAndSet(false, true)) {
            plugin.getLogger().log(Level.WARNING, "Direct entity tracker resend failed (" + problem + "); using fallback");
        }
        if (viewerHandle == null || entityHandle == null) {
            // No server handles (e.g. self-check or unreachable internals): let replaySpawn run instead of claiming success.
            return false;
        }
        if (Tracker.problem() == null) {
            // The tracker works on this server, so it simply does not track this entity right now (e.g. out of range).
            return false;
        }
        boolean hidden = false;
        try {
            viewer.hideEntity(plugin, entity);
            hidden = true;
            viewer.showEntity(plugin, entity);
            return viewer.canSee(entity);
        } catch (Throwable throwable) {
            if (hidden) {
                try {
                    viewer.showEntity(plugin, entity);
                } catch (Throwable ignored) {
                    // nothing more can be done from here
                }
            }
            return false;
        }
    }

    // The entity, but only when this thread may legally touch it.
    private Entity regionOwnedEntity(UUID uuid) {
        try {
            Entity entity = Bukkit.getEntity(uuid);
            return entity != null && Scheduling.owns(entity) ? entity : null;
        } catch (Throwable throwable) {
            return null;
        }
    }

    private void revealHiddenEntities(Player player, PlayerState state) {
        for (PlayerState.HiddenEntity entry : List.copyOf(state.hiddenEntities())) {
            if (entry.uuid != null && Bukkit.getEntity(entry.uuid) == null) {
                state.unhideEntity(entry.id);
                continue;
            }
            revealEntity(player, state, entry.id);
        }
    }

    private record RayCounts(int front, int side, int back, int vertical) {}

    // A canonical ray pattern facing +Z, rotated onto the player at scan time; yawStep/pitchStep are the ray spacing in radians.
    // frontCount: the first rays, within FRONT_CONE_DEGREES of the look direction (what is on the screen), cast first while moving.
    record RayPlan(int count, float[] xs, float[] ys, float[] zs, double yawStep, double pitchStep, int frontCount) {}

    // About the screen: half of the default field of view across the diagonal.
    static final double FRONT_CONE_DEGREES = 50.0;

    private record ChunkXZ(int x, int z) {}
}
