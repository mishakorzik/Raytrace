package com.heonezen.raytrace.engine;

import com.heonezen.raytrace.config.GridSettings;
import com.heonezen.raytrace.util.CellPos;
import com.heonezen.raytrace.util.ConcurrentIntSet;
import com.heonezen.raytrace.util.ConcurrentLongMap;
import com.heonezen.raytrace.util.IntObjectMap;
import com.heonezen.raytrace.util.LongIntMap;
import io.netty.channel.Channel;
import com.heonezen.raytrace.platform.GameWorld;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Predicate;

// Per-player state. Netty threads touch only the concurrent fields; everything else is tick-thread only.
final class PlayerState {

    // An entity withheld from this client: it has no spawn on the client right now.
    static final class HiddenEntity {
        final int id;
        final UUID uuid;
        // The spawn packet to replay if the tracker cannot re-introduce the entity. May be null.
        final Object spawnPacket;

        HiddenEntity(int id, UUID uuid, Object spawnPacket) {
            this.id = id;
            this.uuid = uuid;
            this.spawnPacket = spawnPacket;
        }
    }

    // The last visibility verdict for one entity, so an unchanged situation is not re-ray-traced.
    static final class EntityCheck {
        double eyeX;
        double eyeY;
        double eyeZ;
        double x;
        double y;
        double z;
        int cellVersion;
        long tick;
        int scanId;
        // The entity's larger size (width or height): how far from the line between the eye and the entity its sight rays run.
        double reach;
        boolean hidden;
        // Hidden because it is in hidden terrain (underground), not just behind a wall: no grace delay.
        boolean hiddenTerrain;
        // Tick the still-visible entity was first found occluded, or -1. It is hidden after ENTITY_HIDE_DELAY_TICKS.
        long hiddenSinceTick = -1L;
    }

    // Earned cells: one bit each, grouped by the chunk column of their minimum corner; readable from any thread without allocating.
    private final VisibleCells cells = new VisibleCells();
    private final AtomicInteger cellVersion = new AtomicInteger();

    private final ConcurrentHashMap<Integer, HiddenEntity> hiddenEntities = new ConcurrentHashMap<>();
    private final ConcurrentIntSet hiddenIds = new ConcurrentIntSet();
    // Spawn packets of entities the client currently knows and that could be hidden later.
    private final ConcurrentHashMap<Integer, Object> knownSpawns = new ConcurrentHashMap<>();
    // Entities this plugin just introduced itself; their spawn must not be re-judged at once.
    private final ConcurrentHashMap<Integer, Integer> revealedAt = new ConcurrentHashMap<>();
    // Waypoints this client holds as a direction only, because the exact position was withheld.
    private final Set<UUID> convertedWaypoints = ConcurrentHashMap.newKeySet();
    // Entities the client currently has, both ways round (any thread).
    private final ConcurrentHashMap<UUID, Integer> clientEntities = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, UUID> clientEntityUuids = new ConcurrentHashMap<>();
    // A pass over nearby entities that a time limit cut short (tick thread only).
    private List<Object> entityPass;
    private int entityPassIndex;
    private int entityPassId;

    private volatile Object connection;
    private volatile Channel channel;
    private volatile GameWorld world;

    // Who this is: the player's id and name, and its network listener, which outlives the player object across respawns.
    private volatile UUID uuid;
    private volatile String name = "?";
    private volatile Object listener;
    // The player's eye and look, refreshed every tick (tick thread only).
    final Eye eye = new Eye();
    // The server's teleport count for this connection when last looked at (tick thread only); -1 before the first look.
    private int teleportCount = -1;
    // Ticks in a row the player was found gone without a disconnect (tick thread only).
    private int goneTicks;

    void setIdentity(UUID uuid, String name, Object listener) {
        this.uuid = uuid;
        this.name = name;
        this.listener = listener;
    }

    UUID uuid() {
        return uuid;
    }

    String name() {
        return name;
    }

    Object listener() {
        return listener;
    }

    // Records the server's teleport count; true when it moved on since the last look (the player was teleported).
    boolean noteTeleportCount(int count) {
        int previous = teleportCount;
        teleportCount = count;
        // The server's awaitingTeleport goes up on a teleport and back to 0 when the client confirms it: only the rise is a teleport.
        return previous != -1 && count > previous;
    }

    // Counts a tick in which the player was missing; returns how many in a row.
    int noteGone() {
        return ++goneTicks;
    }

    void noteGone(boolean gone) {
        if (!gone) {
            goneTicks = 0;
        }
    }

    private volatile boolean bypassed;
    private volatile boolean spectator;
    private volatile boolean permissionBypass;
    private volatile boolean eyeCached;
    // Entity id of what the player is riding, or -1. Read by the spawn check on Netty threads.
    private volatile int vehicleId = -1;
    private volatile int viewerId = -1;
    private volatile double eyeX;
    private volatile double eyeY;
    private volatile double eyeZ;

    private long tickCounter;
    private long lastScanTick = Long.MIN_VALUE;
    private long lastEntityScanTick = Long.MIN_VALUE;
    private long lastPermissionTick = Long.MIN_VALUE;
    private String lastScanWorld;
    private double lastScanX;
    private double lastScanY;
    private double lastScanZ;
    private float lastScanYaw;
    private float lastScanPitch;

    private boolean focusValid;
    private double focusX;
    private double focusY;
    private double focusZ;
    private float focusYaw;
    private float focusPitch;

    private boolean bubbleValid;
    private int bubbleX;
    private int bubbleY;
    private int bubbleZ;

    private boolean pendingDeferredReveals;
    private int rayCursor;
    private int rayProgress;
    private int refinePass;
    private List<CellPos> deferredCells = List.of();

    private final IntObjectMap<EntityCheck> entityChecks = new IntObjectMap<>(64);
    private volatile int entityScanId;
    private int endingScanId;
    private final Predicate<EntityCheck> staleCheck = check -> check.scanId != endingScanId;
    private final Predicate<Integer> expiredReveal = scan -> scan < entityScanId - 1;

    // Cells whose neighbours the open-air fill still has to look at (tick thread), nearest to the eye first: what the player looks
    // at closes before the far end of a cavern. A binary min-heap on primitive arrays (packed cell key, distance), so queueing a
    // cell allocates nothing. Bounded; a cell is in the queue at most once.
    private static final int AIR_FILL_MAX_QUEUED = 16_384;
    private long[] airFillKeys = new long[256];
    private float[] airFillDistances = new float[256];
    private int airFillSize;
    private final LongIntMap airFillQueued = new LongIntMap(1024);

    void offerAirFill(CellPos cell) {
        offerAirFill(CellPos.pack(cell.cellX(), cell.cellY(), cell.cellZ()), cell.size());
    }

    // Queues a cell by its packed key; nothing happens if it is queued already. A full queue drops its far half first: while
    // flying it fills with cells left far behind, and the new ones near the player matter more.
    void offerAirFill(long key, int size) {
        if (airFillQueued.get(key, -1) >= 0) {
            return;
        }
        if (airFillSize >= AIR_FILL_MAX_QUEUED) {
            dropFarAirFill(size);
        }
        airFillQueued.put(key, 0);
        pushAirFill(key, fillDistanceSq(key, size));
    }

    // Keeps the nearer half of the queue, measured from where the eye is now, and forgets the rest (they can be queued again).
    private void dropFarAirFill(int size) {
        int count = airFillSize;
        long[] keys = java.util.Arrays.copyOf(airFillKeys, count);
        long[] order = new long[count];
        for (int i = 0; i < count; i++) {
            order[i] = ((long) Float.floatToIntBits(fillDistanceSq(keys[i], size)) << 32) | i;
        }
        java.util.Arrays.sort(order);
        int keep = count / 2;
        airFillSize = 0;
        for (int i = 0; i < count; i++) {
            long key = keys[(int) order[i]];
            if (i < keep) {
                pushAirFill(key, Float.intBitsToFloat((int) (order[i] >>> 32)));
            } else {
                airFillQueued.put(key, -1);
            }
        }
    }

    // Open cells whose look at a neighbour failed only because the eye did not see it from where it was: from another spot it may.
    // They go back into the queue once the eye has moved on, so a lone cube in open air is not left behind for good.
    private static final int FILL_RETRY_MAX = 8_192;
    private static final double FILL_RETRY_MOVE_SQ = 2.0 * 2.0;
    private long[] fillRetryKeys = new long[64];
    private int fillRetrySize;
    private final LongIntMap fillRetryQueued = new LongIntMap(64);
    private boolean fillRetryEyeValid;
    private double fillRetryEyeX;
    private double fillRetryEyeY;
    private double fillRetryEyeZ;

    // Remembers a cell to look at again later; nothing happens if it is remembered already or the list is full.
    void addFillRetry(long key) {
        if (fillRetrySize >= FILL_RETRY_MAX || fillRetryQueued.get(key, -1) >= 0) {
            return;
        }
        if (!fillRetryEyeValid) {
            // The spot it failed from: it is due once the eye has moved away from here.
            fillRetryEyeValid = true;
            fillRetryEyeX = eyeX;
            fillRetryEyeY = eyeY;
            fillRetryEyeZ = eyeZ;
        }
        if (fillRetrySize == fillRetryKeys.length) {
            fillRetryKeys = java.util.Arrays.copyOf(fillRetryKeys, fillRetrySize * 2);
        }
        fillRetryKeys[fillRetrySize++] = key;
        fillRetryQueued.put(key, 0);
    }

    // Whether the scan now running was started with the player neither moving nor turning (tick thread).
    private boolean lastScanStill;
    // Whether the current pass of the ray pattern has been cast in full (tick thread).
    private boolean passComplete;

    void setPassComplete(boolean complete) {
        passComplete = complete;
    }

    boolean lastScanStill() {
        return lastScanStill;
    }

    // Where the rays last queued already-real cells for the fill again (tick thread).
    private boolean reofferValid;
    private double reofferX;
    private double reofferY;
    private double reofferZ;

    // Whether real cells the rays reach may be queued for the fill again: once per new pass of the rays, or once the eye has moved
    // 2 blocks since the last time. Standing still the passes are few, so this ends.
    boolean reofferDue(boolean newPass) {
        if (reofferValid && !newPass) {
            double dx = eyeX - reofferX;
            double dy = eyeY - reofferY;
            double dz = eyeZ - reofferZ;
            if (dx * dx + dy * dy + dz * dz < FILL_RETRY_MOVE_SQ) {
                return false;
            }
        }
        reofferValid = true;
        reofferX = eyeX;
        reofferY = eyeY;
        reofferZ = eyeZ;
        return true;
    }

    // Whether remembered cells are waiting and the eye has moved far enough since the last retry to see them differently.
    boolean fillRetryDue() {
        if (fillRetrySize == 0 || !fillRetryEyeValid) {
            return false;
        }
        double dx = eyeX - fillRetryEyeX;
        double dy = eyeY - fillRetryEyeY;
        double dz = eyeZ - fillRetryEyeZ;
        return dx * dx + dy * dy + dz * dz >= FILL_RETRY_MOVE_SQ;
    }

    // Puts the remembered cells back into the fill queue, when due; true if it did.
    boolean takeFillRetries(int size) {
        if (!fillRetryDue()) {
            return false;
        }
        for (int i = 0; i < fillRetrySize; i++) {
            offerAirFill(fillRetryKeys[i], size);
        }
        fillRetrySize = 0;
        fillRetryQueued.clear();
        // The next failures set the spot afresh.
        fillRetryEyeValid = false;
        return true;
    }

    private float fillDistanceSq(long key, int size) {
        double half = size / 2.0;
        double dx = CellPos.unpackX(key) * (double) size + half - eyeX;
        double dy = CellPos.unpackY(key) * (double) size + half - eyeY;
        double dz = CellPos.unpackZ(key) * (double) size + half - eyeZ;
        return (float) (dx * dx + dy * dy + dz * dz);
    }

    private void pushAirFill(long key, float distance) {
        if (airFillSize == airFillKeys.length) {
            airFillKeys = java.util.Arrays.copyOf(airFillKeys, airFillSize * 2);
            airFillDistances = java.util.Arrays.copyOf(airFillDistances, airFillSize * 2);
        }
        int index = airFillSize++;
        // Sift up.
        while (index > 0) {
            int parent = (index - 1) >>> 1;
            if (airFillDistances[parent] <= distance) {
                break;
            }
            airFillKeys[index] = airFillKeys[parent];
            airFillDistances[index] = airFillDistances[parent];
            index = parent;
        }
        airFillKeys[index] = key;
        airFillDistances[index] = distance;
    }

    // The packed key of the nearest queued cell, removed from the queue; only call while hasAirFill().
    long pollAirFill() {
        long result = airFillKeys[0];
        int last = --airFillSize;
        if (last > 0) {
            long key = airFillKeys[last];
            float distance = airFillDistances[last];
            int index = 0;
            // Sift down.
            while (true) {
                int child = 2 * index + 1;
                if (child >= last) {
                    break;
                }
                if (child + 1 < last && airFillDistances[child + 1] < airFillDistances[child]) {
                    child++;
                }
                if (airFillDistances[child] >= distance) {
                    break;
                }
                airFillKeys[index] = airFillKeys[child];
                airFillDistances[index] = airFillDistances[child];
                index = child;
            }
            airFillKeys[index] = key;
            airFillDistances[index] = distance;
        }
        // Looked at from now on, so the rays may queue it again later (from another position its neighbours can look different).
        airFillQueued.put(result, -1);
        if (airFillSize == 0) {
            airFillQueued.clear();
        } else if (airFillQueued.size() > AIR_FILL_INDEX_LIMIT) {
            // A player who never stops (a long flight) never empties the queue: keep only what is still queued, or the index of
            // every cell ever looked at would grow without end.
            airFillQueued.clear();
            for (int i = 0; i < airFillSize; i++) {
                airFillQueued.put(airFillKeys[i], 0);
            }
        }
        return result;
    }

    // How many cells the queue's index holds (tests).
    int airFillIndexSize() {
        return airFillQueued.size();
    }

    // Entries the queue's index may hold (queued plus already looked at) before it is rebuilt from the queue alone.
    private static final int AIR_FILL_INDEX_LIMIT = AIR_FILL_MAX_QUEUED * 4;

    // Puts a cell back, when the time ran out half-way through its neighbours.
    void requeueAirFill(long key, int size) {
        offerAirFill(key, size);
    }

    boolean hasAirFill() {
        return airFillSize > 0;
    }

    // The ray contexts of this player's scans and look-direction passes, kept and reset for each use (tick thread only).
    RaytraceEngine.RayContext scanContext;
    RaytraceEngine.RayContext focusContext;
    // The deferred cells one scan took over, by key: they are not deferred a second time (tick thread, cleared every scan).
    final LongIntMap carriedCells = new LongIntMap(256);
    final LongIntMap focusTouched = new LongIntMap(512);
    final LongIntMap scanTouched = new LongIntMap(2048);

    Object connection() {
        return connection;
    }

    Channel channel() {
        return channel;
    }

    void setConnection(Object connection, Channel channel) {
        this.connection = connection;
        this.channel = channel;
    }

    GameWorld world() {
        return world;
    }

    void setWorld(GameWorld world) {
        this.world = world;
        noteWorldHeight(world);
    }

    // New cell columns cover this world's height (a mocked world without one keeps the widest range).
    private void noteWorldHeight(GameWorld world) {
        if (world == null) {
            return;
        }
        try {
            cells.setHeightRange(world.getMinHeight(), world.getMaxHeight());
        } catch (RuntimeException ignored) {
            // Keep the previous range.
        }
    }

    boolean isCellVisible(CellPos cell) {
        return cells.contains(cell);
    }

    // The same by coordinates, with no object made.
    boolean isCellVisible(int cellX, int cellY, int cellZ, int cellSize) {
        return cells.contains(cellX, cellY, cellZ, cellSize);
    }

    // Whether the cell holding this block is earned.
    boolean isBlockVisible(int blockX, int blockY, int blockZ, int cellSize) {
        return cells.contains(Math.floorDiv(blockX, cellSize), Math.floorDiv(blockY, cellSize), Math.floorDiv(blockZ, cellSize), cellSize);
    }

    boolean hasVisibleCells() {
        return !cells.isEmpty();
    }

    // Bumped whenever the set of earned cells changes, or more blocks changed near the viewer at once than are kept one by one;
    // entity verdicts depend on it.
    int cellVersion() {
        return cellVersion.get();
    }

    void markCellVisible(CellPos cell) {
        if (cells.add(cell)) {
            cellVersion.incrementAndGet();
        }
    }

    // Takes one earned cell back (any thread): something valuable appeared in it out of the viewer's sight.
    void forgetCell(int cellX, int cellY, int cellZ, int cellSize) {
        if (cells.remove(cellX, cellY, cellZ, cellSize)) {
            cellVersion.incrementAndGet();
        }
    }

    // Whether any earned cell can touch this chunk.
    boolean hasVisibleCellsInChunk(int chunkX, int chunkZ) {
        return columnHasCells(chunkX, chunkZ) || columnHasCells(chunkX - 1, chunkZ) || columnHasCells(chunkX, chunkZ - 1) || columnHasCells(chunkX - 1, chunkZ - 1);
    }

    private boolean columnHasCells(int chunkX, int chunkZ) {
        return cells.hasColumn(chunkX, chunkZ);
    }

    void knowColumn(int chunkX, int chunkZ, int cellSize) {
        if (cells.fillColumn(chunkX, chunkZ, cellSize) != 0) {
            cellVersion.incrementAndGet();
        }
    }

    private final ConcurrentLongMap<Boolean> unmaskedChunks = new ConcurrentLongMap<>();

    void noteUnmaskedChunk(int chunkX, int chunkZ) {
        long key = VisibleCells.columnKey(chunkX, chunkZ);
        if (unmaskedChunks.get(key) == null) {
            unmaskedChunks.put(key, Boolean.TRUE);
        }
    }

    void forgetUnmaskedChunk(int chunkX, int chunkZ) {
        if (!unmaskedChunks.isEmpty()) {
            unmaskedChunks.remove(VisibleCells.columnKey(chunkX, chunkZ));
        }
    }

    void knowUnmaskedChunks(int centerChunkX, int centerChunkZ, int radiusChunks, int cellSize) {
        if (unmaskedChunks.isEmpty()) {
            return;
        }
        unmaskedChunks.forEach((key, value) -> {
            int chunkX = (int) (key >> 32);
            int chunkZ = (int) key;
            if (Math.abs(chunkX - centerChunkX) <= radiusChunks && Math.abs(chunkZ - centerChunkZ) <= radiusChunks) {
                knowColumn(chunkX, chunkZ, cellSize);
            }
        });
        unmaskedChunks.clear();
    }

    private static final int HIDDEN_CHANGES_MAX = 512;
    private final long[] hiddenChanges = new long[HIDDEN_CHANGES_MAX];
    private int hiddenChangeCount;
    private volatile boolean hiddenChangesPending;
    long[] hiddenChangeScratch = new long[HIDDEN_CHANGES_MAX];
    RaytraceEngine.MaskProbe entityProbe;
    // The chunk-mask view of this player, reused for every chunk packet (one network thread at a time).
    RaytraceEngine.ChunkVisibility chunkVisibility;

    void noteHiddenChange(int x, int y, int z) {
        synchronized (hiddenChanges) {
            if (hiddenChangeCount < HIDDEN_CHANGES_MAX) {
                hiddenChanges[hiddenChangeCount++] = CellPos.pack(x, y, z);
            }
        }
        hiddenChangesPending = true;
    }

    boolean hasHiddenChanges() {
        return hiddenChangesPending;
    }

    int takeHiddenChanges(long[] into) {
        synchronized (hiddenChanges) {
            hiddenChangesPending = false;
            int count = Math.min(hiddenChangeCount, into.length);
            System.arraycopy(hiddenChanges, 0, into, 0, count);
            hiddenChangeCount = 0;
            return count;
        }
    }

    // Block changes sent to the viewer near it (any thread): a door that opens, a wall that is built or broken. An entity verdict
    // whose sight line runs past one is traced again at the next scan, instead of being kept until it ages out - a mob behind a
    // door that opened would show up late, and one judged behind a wall that is gone again would still be hidden.
    static final int OCCLUSION_CHANGES_MAX = 64;
    private final long[] occlusionChanges = new long[OCCLUSION_CHANGES_MAX];
    private int occlusionChangeCount;
    private boolean occlusionChangesOverflowed;
    private volatile boolean occlusionChangesPending;
    // Tick thread only: the changes being applied, and the visitor that applies them (made once, so applying allocates nothing).
    private final long[] appliedChanges = new long[OCCLUSION_CHANGES_MAX];
    private int appliedChangeCount;
    private final Consumer<EntityCheck> staleIfCrossed = this::staleIfCrossed;
    // How far past an entity's reach a changed block still counts as on its sight line: half a block's diagonal, plus how far the
    // eye and the entity may each move before the verdict is traced again anyway (0.25 blocks, ENTITY_VERDICT_MOVE_SQ).
    private static final double SIGHT_LINE_MARGIN = 0.87 + 0.25 + 0.25;

    void noteOcclusionChange(int x, int y, int z) {
        synchronized (occlusionChanges) {
            if (occlusionChangeCount < OCCLUSION_CHANGES_MAX) {
                occlusionChanges[occlusionChangeCount++] = CellPos.pack(x, y, z);
            } else {
                occlusionChangesOverflowed = true;
            }
            occlusionChangesPending = true;
        }
    }

    // Too many changes at once to keep (any thread): every verdict is made stale.
    void noteManyOcclusionChanges() {
        synchronized (occlusionChanges) {
            occlusionChangesOverflowed = true;
            occlusionChangesPending = true;
        }
    }

    // Tick thread: the verdicts the block changes noted since the last call may have altered are made stale. When more changed
    // than were kept (an explosion, a piston line), every verdict is.
    void applyOcclusionChanges() {
        if (!occlusionChangesPending) {
            return;
        }
        boolean overflowed;
        synchronized (occlusionChanges) {
            occlusionChangesPending = false;
            appliedChangeCount = occlusionChangeCount;
            System.arraycopy(occlusionChanges, 0, appliedChanges, 0, appliedChangeCount);
            occlusionChangeCount = 0;
            overflowed = occlusionChangesOverflowed;
            occlusionChangesOverflowed = false;
        }
        if (overflowed) {
            cellVersion.incrementAndGet();
        } else if (appliedChangeCount > 0 && !entityChecks.isEmpty()) {
            entityChecks.forEachValue(staleIfCrossed);
        }
    }

    // Stale when a changed block lies within the entity's reach of the line from the eye to the entity's middle: every sample ray
    // of the entity runs inside that distance of the line.
    private void staleIfCrossed(EntityCheck check) {
        double ex = check.eyeX;
        double ey = check.eyeY;
        double ez = check.eyeZ;
        double sx = check.x - ex;
        double sy = check.y + check.reach * 0.5 - ey;
        double sz = check.z - ez;
        double lengthSq = sx * sx + sy * sy + sz * sz;
        double radius = check.reach + SIGHT_LINE_MARGIN;
        double radiusSq = radius * radius;
        for (int i = 0; i < appliedChangeCount; i++) {
            long packed = appliedChanges[i];
            double px = CellPos.unpackX(packed) + 0.5 - ex;
            double py = CellPos.unpackY(packed) + 0.5 - ey;
            double pz = CellPos.unpackZ(packed) + 0.5 - ez;
            double t = lengthSq <= 0.0 ? 0.0 : Math.max(0.0, Math.min(1.0, (px * sx + py * sy + pz * sz) / lengthSq));
            double dx = px - t * sx;
            double dy = py - t * sy;
            double dz = pz - t * sz;
            if (dx * dx + dy * dy + dz * dz <= radiusSq) {
                // Any other value than the current version is stale, and the version only ever grows.
                check.cellVersion = cellVersion.get() - 1;
                return;
            }
        }
    }

    // Forgets the cells whose minimum corner is in this chunk column.
    void forgetColumn(int chunkX, int chunkZ) {
        if (cells.forgetColumn(chunkX, chunkZ) > 0) {
            cellVersion.incrementAndGet();
        }
    }

    // Forgets the cells outside the radius, without sending anything: the client keeps what it saw there, and only changes made
    // there from now on reach it masked until it comes back. Returns how many cells were forgotten.
    int forgetOutside(int centerChunkX, int centerChunkZ, int radiusChunks) {
        // Cells are only earned inside the radius, so nothing new lies outside it until the centre or the radius moves.
        if (forgetValid && centerChunkX == forgetCenterX && centerChunkZ == forgetCenterZ && radiusChunks == forgetRadius) {
            return 0;
        }
        forgetValid = true;
        forgetCenterX = centerChunkX;
        forgetCenterZ = centerChunkZ;
        forgetRadius = radiusChunks;
        int forgotten = cells.forgetOutside(centerChunkX, centerChunkZ, radiusChunks);
        if (forgotten > 0) {
            cellVersion.incrementAndGet();
        }
        return forgotten;
    }

    // Forgets every earned cell and returns them for re-masking (config reload).
    Set<CellPos> forgetInside() {
        Set<CellPos> forgotten = cells.snapshot();
        cells.clear();
        forgetValid = false;
        if (!forgotten.isEmpty()) {
            cellVersion.incrementAndGet();
        }
        lastScanTick = Long.MIN_VALUE;
        lastScanWorld = null;
        pendingDeferredReveals = false;
        refinePass = 0;
        resetFrontier();
        deferredCells = List.of();
        return forgotten;
    }

    // Forces the next terrain scan to run immediately on the next tick, even standing still.
    void invalidateScan() {
        lastScanTick = Long.MIN_VALUE;
    }

    // Forgets the terrain the viewer had earned, without touching the hidden entities.
    void clearVisibleCells() {
        cells.clear();
        forgetValid = false;
        cellVersion.incrementAndGet();
        lastScanTick = Long.MIN_VALUE;
        lastScanWorld = null;
        pendingDeferredReveals = false;
        rayCursor = 0;
        rayProgress = 0;
        refinePass = 0;
        resetFrontier();
        deferredCells = List.of();
        focusValid = false;
        bubbleValid = false;
        entityChecks.clear();
        airFillSize = 0;
        airFillQueued.clear();
        fillRetrySize = 0;
        fillRetryQueued.clear();
        fillRetryEyeValid = false;
        reofferValid = false;
        synchronized (hiddenChanges) {
            hiddenChangeCount = 0;
            hiddenChangesPending = false;
        }
    }

    void incrementTick() {
        tickCounter++;
    }

    long tickCounter() {
        return tickCounter;
    }

    // Whether a terrain scan is due. An idle player gets refinePasses extra passes, shifted between the earlier rays.
    boolean shouldRefreshScan(String worldName, double x, double y, double z, float yaw, float pitch, GridSettings.BlockGrid settings, int refinePasses) {
        long last = lastScanTick;
        if (last != Long.MIN_VALUE && tickCounter - last < settings.scanTicks()) {
            return false;
        }
        boolean sameWorld = worldName.equals(lastScanWorld);
        boolean still = false;
        if (sameWorld) {
            double dx = x - lastScanX;
            double dy = y - lastScanY;
            double dz = z - lastScanZ;
            double moveThresholdSq = settings.moveThresholdBlocks() * settings.moveThresholdBlocks();
            boolean barelyMoved = dx * dx + dy * dy + dz * dz < moveThresholdSq;
            boolean barelyTurned = yawDelta(yaw, lastScanYaw) < settings.yawThresholdDegrees() && Math.abs(pitch - lastScanPitch) < settings.pitchThresholdDegrees();
            still = barelyMoved && barelyTurned;
        }
        lastScanStill = still;
        if (!still) {
            // Real movement: the next idle period refines from the start again.
            refinePass = 0;
            resetFrontier();
        }
        if (still) {
            // Nothing pending means the previous pass is done as well.
            if (passComplete || !pendingDeferredReveals) {
                if (refinePass < refinePasses) {
                    // Nothing moved: the next shifted pass starts at once, even while the fill still has work (it carries on
                    // alongside); these passes are what catch the cubes missed in flight.
                    refinePass++;
                    rayProgress = 0;
                    passComplete = false;
                } else if (!pendingDeferredReveals) {
                    return false;
                }
            }
        } else if (!pendingDeferredReveals || !sameWorld) {
            // A scan started by movement begins a new pass over the ray pattern.
            rayProgress = 0;
            passComplete = false;
        }
        lastScanWorld = worldName;
        lastScanX = x;
        lastScanY = y;
        lastScanZ = z;
        lastScanYaw = yaw;
        lastScanPitch = pitch;
        lastScanTick = tickCounter;
        return true;
    }

    // The idle pass: 0 is the plain pattern, 1 and up the shifted refinement passes.
    int refinePass() {
        return refinePass;
    }

    // Lets an idle player's refinement passes run again, e.g. after a block was broken.
    void restartRefinement() {
        refinePass = 0;
        resetFrontier();
    }

    // Frontier growth (tick thread only): far cells a ray reached, whose neighbours are checked with rays aimed straight at them.
    private static final int FRONTIER_MAX_CELLS = 65_536;

    // Cells waiting for their neighbours to be tested, lowest priority (nearest the crosshair) first: a binary min-heap on primitive
    // arrays (packed cell key, priority), so queueing a cell allocates nothing.
    private static final int FRONTIER_INITIAL_CAPACITY = 256;
    private long[] frontierKeys = new long[FRONTIER_INITIAL_CAPACITY];
    private double[] frontierPriorities = new double[FRONTIER_INITIAL_CAPACITY];
    private int frontierSize;
    private final LongIntMap frontierSeen = new LongIntMap(256);
    // The targeted-ray budget of this idle period; -1 until the engine sets it.
    private int frontierBudget = -1;
    private int frontierRaysLeft = -1;

    private void resetFrontier() {
        frontierSize = 0;
        if (frontierKeys.length > 4096) {
            // A long idle period must not pin a large queue for the rest of the session.
            frontierKeys = new long[FRONTIER_INITIAL_CAPACITY];
            frontierPriorities = new double[FRONTIER_INITIAL_CAPACITY];
        }
        frontierSeen.clear();
        frontierBudget = -1;
        frontierRaysLeft = -1;
    }

    // Sets the targeted-ray budget of this idle period, once.
    void ensureFrontierBudget(int budget) {
        if (frontierBudget < 0) {
            frontierBudget = budget;
            frontierRaysLeft = budget;
        }
    }

    // Marks a cell as considered in this idle period; false if it already was (or the period has looked at as many cells as it may).
    boolean markFrontierSeen(long cellKey) {
        if (frontierSeen.size() >= FRONTIER_MAX_CELLS || frontierSeen.get(cellKey, -1) >= 0) {
            return false;
        }
        frontierSeen.put(cellKey, 0);
        return true;
    }

    // Undoes markFrontierSeen for a cell whose test was cut short, so it is tested again.
    void forgetFrontierSeen(long cellKey) {
        frontierSeen.put(cellKey, -1);
    }

    // Starts the ray pattern over from the current cursor.
    void restartPass() {
        rayProgress = 0;
    }

    // Adds a reached cell whose neighbours still have to be checked.
    void offerFrontierSeed(long cellKey, double priority) {
        if (markFrontierSeen(cellKey)) {
            pushFrontier(cellKey, priority);
        }
    }

    // Adds a cell that was just reached (already marked as seen).
    void enqueueFrontier(long cellKey, double priority) {
        pushFrontier(cellKey, priority);
    }

    boolean hasFrontier() {
        return frontierSize > 0 && frontierRaysLeft != 0;
    }

    // Takes the most important waiting cell. A cell that could not be finished goes back with enqueueFrontier.
    long pollFrontier() {
        long result = frontierKeys[0];
        int last = --frontierSize;
        if (last > 0) {
            long key = frontierKeys[last];
            double priority = frontierPriorities[last];
            int index = 0;
            // Sift down.
            while (true) {
                int child = 2 * index + 1;
                if (child >= last) {
                    break;
                }
                if (child + 1 < last && frontierPriorities[child + 1] < frontierPriorities[child]) {
                    child++;
                }
                if (frontierPriorities[child] >= priority) {
                    break;
                }
                frontierKeys[index] = frontierKeys[child];
                frontierPriorities[index] = frontierPriorities[child];
                index = child;
            }
            frontierKeys[index] = key;
            frontierPriorities[index] = priority;
        }
        return result;
    }

    private void pushFrontier(long key, double priority) {
        // A priority that is not a number goes last, as Double.compare would order it.
        double value = Double.isNaN(priority) ? Double.POSITIVE_INFINITY : priority;
        if (frontierSize == frontierKeys.length) {
            frontierKeys = java.util.Arrays.copyOf(frontierKeys, frontierSize * 2);
            frontierPriorities = java.util.Arrays.copyOf(frontierPriorities, frontierSize * 2);
        }
        int index = frontierSize++;
        // Sift up.
        while (index > 0) {
            int parent = (index - 1) >>> 1;
            if (frontierPriorities[parent] <= value) {
                break;
            }
            frontierKeys[index] = frontierKeys[parent];
            frontierPriorities[index] = frontierPriorities[parent];
            index = parent;
        }
        frontierKeys[index] = key;
        frontierPriorities[index] = value;
    }

    // How many targeted rays this idle period has used (self-check).
    int frontierRaysUsed() {
        return frontierBudget < 0 ? 0 : frontierBudget - frontierRaysLeft;
    }

    // Takes one targeted ray from the idle period's budget; false when it is used up.
    boolean takeFrontierRay() {
        if (frontierRaysLeft == 0) {
            return false;
        }
        if (frontierRaysLeft > 0) {
            frontierRaysLeft--;
        }
        return true;
    }

    void setPendingDeferredReveals(boolean pending) {
        pendingDeferredReveals = pending;
    }

    int rayCursor() {
        return rayCursor;
    }

    int rayProgress() {
        return rayProgress;
    }

    // The next ray of the front cone (the part of the pattern on the screen) for a moving player's scans.
    private int frontCursor;

    int frontCursor() {
        return frontCursor;
    }

    void advanceFrontCursor(int cast, int frontCount) {
        frontCursor = frontCount <= 0 ? 0 : (frontCursor + cast) % frontCount;
    }

    // Records how many rays this scan cast; the next scan continues after them.
    void advanceRays(int cast, int planSize) {
        if (planSize <= 0) {
            rayCursor = 0;
            return;
        }
        rayCursor = (rayCursor + cast) % planSize;
        rayProgress += cast;
    }

    // Cells a scan found but had no room to send get one more scan, and only a fresh one: a cell is revealed with what is in it at
    // that moment, so one kept for seconds could show ore hidden there since the rays saw it (a cave filled in meanwhile). Older
    // ones are dropped; the rays find them again if they are still in view.
    private static final long DEFERRED_MAX_AGE_TICKS = 10;
    private long deferredTick;

    // The deferred cells, handed over (the caller may change the list): an empty one when there are none or they are too old.
    List<CellPos> takeDeferredCells() {
        List<CellPos> result = deferredCells;
        deferredCells = List.of();
        return tickCounter - deferredTick > DEFERRED_MAX_AGE_TICKS ? List.of() : result;
    }

    void setDeferredCells(List<CellPos> cells) {
        deferredCells = cells;
        deferredTick = tickCounter;
    }

    // Whether the cheap every-tick look-direction pass is worth running: it is skipped while the player neither moves nor turns.
    boolean shouldRunFocus(double x, double y, double z, float yaw, float pitch) {
        if (focusValid) {
            double dx = x - focusX;
            double dy = y - focusY;
            double dz = z - focusZ;
            if (dx * dx + dy * dy + dz * dz < 0.0225 && yawDelta(yaw, focusYaw) < 1.5F && Math.abs(pitch - focusPitch) < 1.0F) {
                return false;
            }
        }
        focusValid = true;
        focusX = x;
        focusY = y;
        focusZ = z;
        focusYaw = yaw;
        focusPitch = pitch;
        return true;
    }

    // Whether the player's body-sized safety bubble moved to another block.
    boolean bubbleMoved(int blockX, int blockY, int blockZ) {
        if (bubbleValid && bubbleX == blockX && bubbleY == blockY && bubbleZ == blockZ) {
            return false;
        }
        bubbleValid = true;
        bubbleX = blockX;
        bubbleY = blockY;
        bubbleZ = blockZ;
        return true;
    }

    // Forces the next focus pass and bubble to run, e.g. after a teleport.
    void invalidateFocus() {
        focusValid = false;
        bubbleValid = false;
        lastScanTick = Long.MIN_VALUE;
    }

    // Whether the hidden-entity scan is due.
    boolean shouldRefreshEntityScan(long intervalTicks) {
        long last = lastEntityScanTick;
        if (last != Long.MIN_VALUE && tickCounter - last < intervalTicks) {
            return false;
        }
        lastEntityScanTick = tickCounter;
        return true;
    }

    // Whether the permission lookup is due again (it is far more expensive than a game-mode read).
    boolean shouldRefreshPermission(long intervalTicks) {
        long last = lastPermissionTick;
        if (last != Long.MIN_VALUE && tickCounter - last < intervalTicks) {
            return false;
        }
        lastPermissionTick = tickCounter;
        return true;
    }

    private static float yawDelta(float a, float b) {
        float delta = Math.abs(a - b) % 360.0F;
        return delta > 180.0F ? 360.0F - delta : delta;
    }

    boolean bypassed() {
        return bypassed;
    }

    void setSpectator(boolean value) {
        spectator = value;
        bypassed = value || permissionBypass;
    }

    void setPermissionBypass(boolean value) {
        permissionBypass = value;
        bypassed = value || spectator;
    }

    void updateEye(double x, double y, double z) {
        eyeX = x;
        eyeY = y;
        eyeZ = z;
        eyeCached = true;
    }

    boolean hasEye() {
        return eyeCached;
    }

    int vehicleId() {
        return vehicleId;
    }

    // The viewer's own entity id, or -1 before the first tick.
    int viewerId() {
        return viewerId;
    }

    void setViewerId(int entityId) {
        viewerId = entityId;
    }

    void setVehicleId(int entityId) {
        vehicleId = entityId;
    }

    double eyeX() {
        return eyeX;
    }

    double eyeY() {
        return eyeY;
    }

    double eyeZ() {
        return eyeZ;
    }

    // Whether the client must not hear about this entity right now. Safe on any thread.
    boolean isEntityHidden(int entityId) {
        return hiddenIds.contains(entityId);
    }

    boolean hasHiddenEntities() {
        return !hiddenIds.isEmpty();
    }

    Collection<HiddenEntity> hiddenEntities() {
        return hiddenEntities.values();
    }

    // Starts withholding an entity.
    HiddenEntity hideEntity(int entityId, UUID entityUuid, Object spawnPacket) {
        HiddenEntity entry = new HiddenEntity(entityId, entityUuid, spawnPacket);
        // Either the client never got it, or it is being taken away right now.
        noteClientRemove(entityId);
        hiddenEntities.put(entityId, entry);
        hiddenIds.add(entityId);
        return entry;
    }

    // Stops withholding an entity; the caller then has to re-introduce it to the client.
    HiddenEntity unhideEntity(int entityId) {
        // The id leaves the fast set first, so packets queued after this point are not dropped.
        hiddenIds.remove(entityId);
        return hiddenEntities.remove(entityId);
    }

    // Records that a spawn for this entity went out to the client. Safe on any thread.
    void noteClientSpawn(int entityId, UUID uuid) {
        UUID previous = clientEntityUuids.put(entityId, uuid);
        if (previous != null && !previous.equals(uuid)) {
            clientEntities.remove(previous, entityId);
        }
        clientEntities.put(uuid, entityId);
    }

    // The viewer's own projectiles on the client (any thread).
    private final ConcurrentIntSet ownProjectiles = new ConcurrentIntSet();

    void markOwnProjectile(int entityId) {
        ownProjectiles.add(entityId);
    }

    boolean isOwnProjectile(int entityId) {
        return !ownProjectiles.isEmpty() && ownProjectiles.contains(entityId);
    }

    // Records that the client no longer has this entity. Safe on any thread.
    void noteClientRemove(int entityId) {
        if (ownProjectiles.contains(entityId)) {
            ownProjectiles.remove(entityId);
        }
        UUID uuid = clientEntityUuids.remove(entityId);
        if (uuid != null) {
            clientEntities.remove(uuid, entityId);
        }
    }

    // Whether the client currently has this entity, i.e. already knows where it is.
    boolean isOnClient(UUID uuid) {
        return clientEntities.containsKey(uuid);
    }

    // The client dropped every entity (respawn, world change, login).
    void forgetClientEntities() {
        clientEntityUuids.clear();
        clientEntities.clear();
        ownProjectiles.clear();
    }

    // The current pass over nearby entities, or null between passes (tick thread only).
    List<Object> entityPass() {
        return entityPass;
    }

    int entityPassId() {
        return entityPassId;
    }

    int entityPassIndex() {
        return entityPassIndex;
    }

    void startEntityPass(List<Object> entities, int passId) {
        entityPass = entities;
        entityPassId = passId;
        entityPassIndex = 0;
    }

    void setEntityPassIndex(int index) {
        entityPassIndex = index;
    }

    void finishEntityPass() {
        entityPass = null;
    }

    boolean isWaypointConverted(UUID uuid) {
        return convertedWaypoints.contains(uuid);
    }

    void markWaypointConverted(UUID uuid) {
        convertedWaypoints.add(uuid);
    }

    void forgetConvertedWaypoint(UUID uuid) {
        convertedWaypoints.remove(uuid);
    }

    boolean hasKnownSpawns() {
        return !knownSpawns.isEmpty();
    }

    void rememberSpawn(int entityId, Object packet) {
        knownSpawns.put(entityId, packet);
    }

    Object takeSpawn(int entityId) {
        return knownSpawns.remove(entityId);
    }

    void forgetSpawn(int entityId) {
        knownSpawns.remove(entityId);
    }

    // Remembers that an entity was just introduced, so its fresh spawn passes unjudged.
    void markRevealed(int entityId) {
        revealedAt.put(entityId, entityScanId);
    }

    boolean recentlyRevealed(int entityId) {
        return !revealedAt.isEmpty() && revealedAt.containsKey(entityId);
    }

    void clearEntities() {
        revealedAt.clear();
        hiddenEntities.clear();
        hiddenIds.clear();
        convertedWaypoints.clear();
        knownSpawns.clear();
        entityChecks.clear();
        forgetClientEntities();
        entityPass = null;
    }

    int beginEntityScan() {
        int id = entityScanId + 1;
        entityScanId = id;
        // A reveal is only exempt for about one scan; after that the normal verdict applies.
        if (!revealedAt.isEmpty()) {
            revealedAt.values().removeIf(expiredReveal);
        }
        return id;
    }

    EntityCheck entityCheck(int entityId) {
        return entityChecks.get(entityId);
    }

    EntityCheck newEntityCheck(int entityId) {
        EntityCheck check = new EntityCheck();
        entityChecks.put(entityId, check);
        return check;
    }

    // Drops verdicts of entities that were not part of the scan that just ended.
    void endEntityScan(int scanId) {
        endingScanId = scanId;
        entityChecks.removeIf(staleCheck);
    }

    private record PendingBubble(UUID worldId, int gridSize, long[] cellKeys) {}

    // Client resets (login, respawn, world change) seen on the Netty thread; the tick thread catches up with them.
    private final AtomicInteger clientResets = new AtomicInteger();
    private int handledClientResets;
    private volatile PendingBubble pendingBubble;
    // Where forgetOutside last looked (tick thread only; a reset from Netty only empties the cells, which needs no new look).
    private boolean forgetValid;
    private int forgetCenterX;
    private int forgetCenterZ;
    private int forgetRadius;
    // Ticks in a row the client's world and the player's world disagreed (tick thread only).
    private int worldMismatchTicks;

    void noteRespawnBubble(UUID worldId, int gridSize, long[] cellKeys) {
        if (worldId != null && cellKeys != null && cellKeys.length > 0) {
            pendingBubble = new PendingBubble(worldId, gridSize, cellKeys);
        }
    }

    void clearPendingBubble() {
        pendingBubble = null;
    }

    // The client has just dropped its whole world (any thread). Nothing it had earned or knew survives, and every
    // packet after this one belongs to newWorld; null keeps the current world when the packet names none.
    void onClientReset(GameWorld newWorld) {
        cells.clear();
        PendingBubble pending = pendingBubble;
        pendingBubble = null;
        if (newWorld != null) {
            world = newWorld;
            noteWorldHeight(newWorld);
            if (pending != null && pending.worldId().equals(newWorld.getUID())) {
                for (long key : pending.cellKeys()) {
                    cells.add(new CellPos(CellPos.unpackX(key), CellPos.unpackY(key), CellPos.unpackZ(key), pending.gridSize()));
                }
            }
        }
        cellVersion.incrementAndGet();
        revealedAt.clear();
        hiddenEntities.clear();
        hiddenIds.clear();
        convertedWaypoints.clear();
        knownSpawns.clear();
        forgetClientEntities();
        unmaskedChunks.clear();
        clientResets.incrementAndGet();
    }

    // Tick thread: true once after each client reset; the caller then drops its own pending work too.
    boolean takeClientReset() {
        int now = clientResets.get();
        if (now == handledClientResets) {
            return false;
        }
        handledClientResets = now;
        return true;
    }

    // Tick thread: counts how long the worlds disagree; resets once they agree.
    int noteWorldMismatch(boolean mismatch) {
        worldMismatchTicks = mismatch ? worldMismatchTicks + 1 : 0;
        return worldMismatchTicks;
    }

    // Forgets everything: used when the player changes world.
    void clear() {
        pendingBubble = null;
        clearVisibleCells();
        clearEntities();
        lastEntityScanTick = Long.MIN_VALUE;
        eyeCached = false;
    }
}
