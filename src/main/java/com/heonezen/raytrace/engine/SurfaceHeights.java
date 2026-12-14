package com.heonezen.raytrace.engine;

import com.heonezen.raytrace.config.WorldSettings;
import com.heonezen.raytrace.platform.BlockStates;
import com.heonezen.raytrace.platform.GameWorld;
import com.heonezen.raytrace.platform.Handles;
import com.heonezen.raytrace.util.Mappings;
import com.heonezen.raytrace.util.NmsBlockReader;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

// Lowers the configured masking ceiling to each column's real surface.
public final class SurfaceHeights {

    // A surface height that could not be read.
    static final int UNKNOWN = Integer.MIN_VALUE;

    private SurfaceHeights() {}

    // Self-checks only: made-up terrain for a world with no server level behind it, by world id.
    interface TestChunk {
        // The highest block that blocks motion and is no leaf (what MOTION_BLOCKING_NO_LEAVES reports, minus one), or minY - 1.
        int surface(int x, int z);

        // The block-state flags (BlockStates) of a block.
        int flags(int x, int y, int z);

        // Whether a block is solid ground: it occludes, and OCEAN_FLOOR would stop on it.
        boolean solid(int x, int y, int z);

        // Whether a block holds a fluid.
        boolean fluid(int x, int y, int z);

        // Whether the MOTION_BLOCKING_NO_LEAVES height map counts a block.
        boolean countsAsSurface(int x, int y, int z);
    }

    private static final Map<UUID, TestChunk> TEST_CHUNKS = new ConcurrentHashMap<>();

    static void useTestTerrain(GameWorld world, TestChunk chunk) {
        if (chunk == null) {
            TEST_CHUNKS.remove(world.getUID());
        } else {
            TEST_CHUNKS.put(world.getUID(), chunk);
        }
    }

    // Hard cutoff for one column.
    public static int hardCeiling(GameWorld world, WorldSettings worldSettings, int x, int z) {
        int configuredCeiling = Math.min(worldSettings.maskCeilingY(), world.getMaxHeight());
        int minY = world.getMinHeight();
        if (configuredCeiling <= minY || worldSettings.surfaceBuffer() < 0) {
            return configuredCeiling;
        }
        Object chunk = Nms.chunkAt(world, x >> 4, z >> 4);
        if (chunk == null) {
            // Never load a chunk just to measure it; an unloaded chunk is not on screen, so the flat ceiling is safe.
            return configuredCeiling;
        }
        int surfaceY = Nms.surfaceY(chunk, world, x & 15, z & 15);
        if (surfaceY == UNKNOWN) {
            return configuredCeiling;
        }
        return resolveHardCeiling(configuredCeiling, minY, surfaceY);
    }

    public static long columnCeilings(GameWorld world, WorldSettings worldSettings, int x, int z) {
        int configuredCeiling = Math.min(worldSettings.maskCeilingY(), world.getMaxHeight());
        int minY = world.getMinHeight();
        int surfaceBuffer = worldSettings.surfaceBuffer();
        if (configuredCeiling <= minY || surfaceBuffer < 0) {
            return packCeilings(configuredCeiling, configuredCeiling);
        }
        Object chunk = Nms.chunkAt(world, x >> 4, z >> 4);
        if (chunk == null) {
            return packCeilings(configuredCeiling, configuredCeiling);
        }
        int surfaceY = Nms.surfaceY(chunk, world, x & 15, z & 15);
        if (surfaceY == UNKNOWN) {
            return packCeilings(configuredCeiling, configuredCeiling);
        }
        return packCeilings(resolveCeiling(configuredCeiling, minY, surfaceBuffer, chunk, x & 15, z & 15, surfaceY), resolveHardCeiling(configuredCeiling, minY, surfaceY));
    }

    public static long packCeilings(int soil, int hard) {
        return ((long) soil << 32) | (hard & 0xFFFFFFFFL);
    }

    public static int soilOf(long packed) {
        return (int) (packed >> 32);
    }

    public static int hardOf(long packed) {
        return (int) packed;
    }

    // Masking ceiling for one column: the Y at and above which nothing is masked.
    public static int effectiveCeiling(GameWorld world, WorldSettings worldSettings, int x, int z) {
        int configuredCeiling = Math.min(worldSettings.maskCeilingY(), world.getMaxHeight());
        int minY = world.getMinHeight();
        if (configuredCeiling <= minY) {
            return configuredCeiling;
        }
        int surfaceBuffer = worldSettings.surfaceBuffer();
        if (surfaceBuffer < 0) {
            // Surface-awareness disabled for this world.
            return configuredCeiling;
        }
        int localX = x & 15;
        int localZ = z & 15;
        // The loaded chunk's primed height map; an unloaded chunk is not on screen, so the flat ceiling is safe.
        Object chunk = Nms.chunkAt(world, x >> 4, z >> 4);
        if (chunk == null) {
            return configuredCeiling;
        }
        int surfaceY = Nms.surfaceY(chunk, world, localX, localZ);
        if (surfaceY == UNKNOWN) {
            // Unreadable surface: stay flat, which never exposes a block.
            return configuredCeiling;
        }
        return resolveCeiling(configuredCeiling, minY, surfaceBuffer, chunk, localX, localZ, surfaceY);
    }

    // A chunk's per-column ceilings (soil buffer) and hard cutoffs (ores). fromTerrain false is a flat fallback, never cached.
    public record ChunkCeilings(int[] values, int[] oreValues, boolean fromTerrain) {}

    // Per-column ceilings indexed by x * 16 + z; packet height map first, then the loaded chunk.
    public static ChunkCeilings ceilingsForChunk(GameWorld world, WorldSettings worldSettings, int chunkX, int chunkZ, Object chunkData) {
        int configuredCeiling = Math.min(worldSettings.maskCeilingY(), world.getMaxHeight());
        int minY = world.getMinHeight();
        int maxY = world.getMaxHeight();
        int[] ceilings = new int[256];
        int[] oreCeilings = new int[256];
        Arrays.fill(ceilings, configuredCeiling);
        Arrays.fill(oreCeilings, configuredCeiling);
        int surfaceBuffer = worldSettings.surfaceBuffer();
        if (surfaceBuffer < 0 || configuredCeiling <= minY) {
            return new ChunkCeilings(ceilings, oreCeilings, false);
        }

        // Packet height map: plain data, safe on the Netty thread.
        long[] packetHeights = PacketHeights.raw(chunkData);
        int bits = PacketHeights.bits(maxY - minY);
        if (packetHeights != null && bits > 0 && PacketHeights.fits(packetHeights, bits)) {
            Object chunk = Nms.chunkAt(world, chunkX, chunkZ);
            boolean decodedAny = false;
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    int raw = PacketHeights.decode(packetHeights, bits, x, z);
                    if (raw < 0) {
                        continue;
                    }
                    decodedAny = true;
                    int surfaceY = raw + minY - 1;
                    int index = x * 16 + z;
                    if (surfaceY < minY) {
                        // Empty column: fake stone here would itself be visible.
                        ceilings[index] = minY;
                        oreCeilings[index] = minY;
                        continue;
                    }
                    if (surfaceY >= maxY) {
                        continue;
                    }
                    // The packet map counts water, so resolve fluid columns to the seabed via the live chunk.
                    if (chunk != null) {
                        surfaceY = Nms.adjustSurface(chunk, world, x, z, surfaceY);
                    }
                    if (surfaceY < minY) {
                        ceilings[index] = minY;
                        oreCeilings[index] = minY;
                        continue;
                    }
                    boolean soft = chunk != null && Nms.isSoftSurface(chunk, x, z, surfaceY, minY);
                    ceilings[index] = resolveCeiling(configuredCeiling, minY, surfaceBuffer, soft, surfaceY);
                    oreCeilings[index] = resolveHardCeiling(configuredCeiling, minY, surfaceY);
                }
            }
            if (decodedAny) {
                return new ChunkCeilings(ceilings, oreCeilings, true);
            }
        }

        Object chunk = Nms.chunkAt(world, chunkX, chunkZ);
        if (chunk == null) {
            return new ChunkCeilings(ceilings, oreCeilings, false);
        }
        boolean readAny = false;
        boolean primed = Nms.isPrimed(chunk);
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                int surfaceY = Nms.surfaceY(chunk, world, x, z, primed);
                if (surfaceY == UNKNOWN) {
                    continue;
                }
                readAny = true;
                int index = x * 16 + z;
                if (surfaceY < minY) {
                    ceilings[index] = minY;
                    oreCeilings[index] = minY;
                    continue;
                }
                ceilings[index] = resolveCeiling(configuredCeiling, minY, surfaceBuffer, chunk, x, z, surfaceY);
                oreCeilings[index] = resolveHardCeiling(configuredCeiling, minY, surfaceY);
            }
        }
        return new ChunkCeilings(ceilings, oreCeilings, readAny);
    }

    // Applies only the configured cap: the surface buffer never raises the hard cutoff.
    private static int resolveHardCeiling(int configuredCeiling, int minY, int surfaceY) {
        return Math.min(configuredCeiling, Math.max(surfaceY, minY));
    }

    // Applies the surface buffer and configured cap to one column whose surface Y is known.
    private static int resolveCeiling(int configuredCeiling, int minY, int surfaceBuffer, Object chunk, int localX, int localZ, int surfaceY) {
        return resolveCeiling(configuredCeiling, minY, surfaceBuffer, Nms.isSoftSurface(chunk, localX, localZ, surfaceY, minY), surfaceY);
    }

    private static int resolveCeiling(int configuredCeiling, int minY, int surfaceBuffer, boolean softSurface, int surfaceY) {
        int naturalCeiling;
        if (surfaceBuffer > 0 && softSurface) {
            // Soil: keep the walkable layer real.
            naturalCeiling = surfaceY - surfaceBuffer + 1;
        } else {
            // Hard ground: the surface itself is hidden, so the ores inside stay hidden too.
            naturalCeiling = surfaceY;
        }
        return Math.min(configuredCeiling, Math.max(naturalCeiling, minY));
    }

    // Reflective access to the server's chunk height maps and block states.
    private static final class Nms {

        private static final MethodType OBJ_TO_BOOL = MethodType.methodType(boolean.class, Object.class);

        private static final Object MOTION_BLOCKING_NO_LEAVES;
        private static final Object OCEAN_FLOOR;
        private static final Predicate<Object> SURFACE_PREDICATE;
        private static final Predicate<Object> OCEAN_FLOOR_PREDICATE;
        private static final MethodHandle PRIMED;
        private static final MethodHandle HEIGHT;
        private static final MethodHandle FLUID;
        private static final MethodHandle FLUID_EMPTY;
        private static final MethodHandle OCCLUDES;
        private static final boolean AVAILABLE;

        static {
            Object motionBlocking = null;
            Object oceanFloorType = null;
            Predicate<Object> surfacePredicate = null;
            Predicate<Object> oceanFloorPredicate = null;
            MethodHandle primedHandle = null;
            MethodHandle heightHandle = null;
            Class<?> heightmapTypes = Handles.type("net.minecraft.world.level.levelgen.Heightmap$Types");
            Class<?> chunkClass = Handles.type("net.minecraft.world.level.chunk.ChunkAccess");
            Class<?> stateBase = Handles.type("net.minecraft.world.level.block.state.BlockBehaviour$BlockStateBase");
            try {
                motionBlocking = Handles.staticValue(heightmapTypes, "MOTION_BLOCKING_NO_LEAVES");
                primedHandle = Handles.virtual(chunkClass, MethodType.methodType(boolean.class, Object.class, Object.class), new Class<?>[]{heightmapTypes}, "hasPrimedHeightmap");
                heightHandle = Handles.virtual(chunkClass, MethodType.methodType(int.class, Object.class, Object.class, int.class, int.class), new Class<?>[]{heightmapTypes, int.class, int.class}, "getHeight");
                surfacePredicate = predicateOf(heightmapTypes, motionBlocking);
                // MOTION_BLOCKING_NO_LEAVES counts fluids and would report the water surface; OCEAN_FLOOR ignores fluids and gives the seabed.
                oceanFloorType = Handles.staticValue(heightmapTypes, "OCEAN_FLOOR");
                oceanFloorPredicate = predicateOf(heightmapTypes, oceanFloorType);
            } catch (Throwable ignored) {
                // Accessors stay null and callers fall back.
            }
            MOTION_BLOCKING_NO_LEAVES = motionBlocking;
            OCEAN_FLOOR = oceanFloorType;
            SURFACE_PREDICATE = surfacePredicate;
            OCEAN_FLOOR_PREDICATE = oceanFloorPredicate;
            PRIMED = primedHandle;
            HEIGHT = heightHandle;
            FLUID = Handles.getter(stateBase, MethodType.methodType(Object.class, Object.class), "getFluidState");
            FLUID_EMPTY = Handles.getter(Handles.type("net.minecraft.world.level.material.FluidState"), OBJ_TO_BOOL, "isEmpty");
            OCCLUDES = Handles.getter(stateBase, OBJ_TO_BOOL, "canOcclude");
            AVAILABLE = heightmapTypes != null && motionBlocking != null && primedHandle != null && heightHandle != null;
        }

        @SuppressWarnings("unchecked")
        private static Predicate<Object> predicateOf(Class<?> heightmapTypes, Object type) throws ReflectiveOperationException {
            if (type == null) {
                return null;
            }
            Method method = Mappings.anyMethod(heightmapTypes, "isOpaque");
            Object predicate = method.invoke(type);
            return predicate instanceof Predicate<?> value ? (Predicate<Object>) value : null;
        }

        private Nms() {}

        // Why surfaces cannot be read on this version, or null.
        static String problem() {
            if (!AVAILABLE) {
                return "Heightmap.Types / ChunkAccess.hasPrimedHeightmap / getHeight was not found";
            }
            if (SURFACE_PREDICATE == null || OCEAN_FLOOR_PREDICATE == null) {
                return "Heightmap.Types.isOpaque could not be read";
            }
            return null;
        }

        // The already-loaded server chunk, or null if unavailable (made-up terrain for a self-check world).
        static Object chunkAt(GameWorld world, int chunkX, int chunkZ) {
            if (world.level() == null) {
                return TEST_CHUNKS.get(world.getUID());
            }
            return AVAILABLE ? NmsBlockReader.chunkAt(world, chunkX, chunkZ) : null;
        }

        // Whether a height map of this chunk is primed; false on failure.
        static boolean isPrimed(Object chunk, Object type) {
            if (chunk instanceof TestChunk) {
                return true;
            }
            if (!AVAILABLE || type == null) {
                return false;
            }
            try {
                return (boolean) PRIMED.invokeExact(chunk, type);
            } catch (Throwable throwable) {
                return false;
            }
        }

        // Whether the motion-blocking height map is primed.
        static boolean isPrimed(Object chunk) {
            return isPrimed(chunk, MOTION_BLOCKING_NO_LEAVES);
        }

        // Height-map Y of one column, or UNKNOWN; the caller must have checked priming first.
        private static int heightAtPrimed(Object chunk, int x, int z, Object type) {
            if (!AVAILABLE || type == null) {
                return UNKNOWN;
            }
            try {
                return (int) HEIGHT.invokeExact(chunk, type, x, z);
            } catch (Throwable throwable) {
                return UNKNOWN;
            }
        }

        // Primed OCEAN_FLOOR height of one column, or UNKNOWN.
        private static int oceanFloorAt(Object chunk, int x, int z) {
            if (chunk instanceof TestChunk) {
                // The test terrain answers by scanning (the direct scan below).
                return UNKNOWN;
            }
            if (OCEAN_FLOOR == null || !isPrimed(chunk, OCEAN_FLOOR)) {
                return UNKNOWN;
            }
            return heightAtPrimed(chunk, x, z, OCEAN_FLOOR);
        }

        // Real terrain surface of one column, or UNKNOWN: the primed height map, otherwise a direct block scan.
        static int surfaceY(Object chunk, GameWorld world, int x, int z) {
            return surfaceY(chunk, world, x, z, isPrimed(chunk));
        }

        // The same, with the priming of the motion-blocking map already known (it is the same for every column of a chunk).
        static int surfaceY(Object chunk, GameWorld world, int x, int z, boolean primed) {
            if (chunk instanceof TestChunk test) {
                return adjustSurface(chunk, world, x, z, test.surface(x, z));
            }
            if (!AVAILABLE) {
                return UNKNOWN;
            }
            if (primed) {
                int height = heightAtPrimed(chunk, x, z, MOTION_BLOCKING_NO_LEAVES);
                if (height != UNKNOWN) {
                    // ChunkAccess.getHeight already answers with the topmost block, not the free block above it.
                    return adjustSurface(chunk, world, x, z, height);
                }
            }
            Predicate<Object> predicate = SURFACE_PREDICATE;
            if (predicate == null) {
                return UNKNOWN;
            }
            try {
                int minY = world.getMinHeight();
                for (int y = world.getMaxHeight() - 1; y >= minY; y--) {
                    Object state = stateAt(chunk, x, y, z);
                    if (state != null && predicate.test(state)) {
                        return adjustSurface(chunk, world, x, z, y);
                    }
                }
                // Void column, not surface at minY.
                return minY - 1;
            } catch (Throwable throwable) {
                return UNKNOWN;
            }
        }

        // Resolves a height-map surface to real terrain: through cover first, then through fluid or an ice cap to the floor.
        static int adjustSurface(Object chunk, GameWorld world, int x, int z, int surfaceY) {
            return adjustForFluids(chunk, world, x, z, adjustForCover(chunk, world, x, z, surfaceY));
        }

        // What a surface is looked through to the ground below: wood and leaves, so trees leave no fake-stone pillar, and see-through
        // blocks (bars, panes), so what stands under a cage or a pane roof - the fire and crystal on an End pillar - is not taken for
        // underground and hidden, while it is in plain view and its light shines out through them.
        private static final int COVER = BlockStates.VEGETATION | BlockStates.SEE_THROUGH;

        // Replaces a surface of cover with the ground below.
        private static int adjustForCover(Object chunk, GameWorld world, int x, int z, int surfaceY) {
            if (chunk == null) {
                return surfaceY;
            }
            try {
                int minY = world.getMinHeight();
                if (surfaceY < minY || surfaceY >= world.getMaxHeight()) {
                    return surfaceY;
                }
                if ((flagsAt(chunk, x, surfaceY, z) & COVER) == 0) {
                    return surfaceY;
                }
                for (int y = surfaceY - 1; y >= minY; y--) {
                    int flags = flagsAt(chunk, x, y, z);
                    if (flags == 0 && !known(chunk, x, y, z)) {
                        // Unknown state: keep the height-map answer.
                        return surfaceY;
                    }
                    // Below the cover the height map's own rule again: what it does not count (fire, a torch) is looked past.
                    if ((flags & (COVER | BlockStates.AIR)) != 0 || !countsAsSurface(chunk, x, y, z)) {
                        continue;
                    }
                    return y;
                }
                return minY - 1;
            } catch (Throwable throwable) {
                return surfaceY;
            }
        }

        // Turns a fluid or ice-capped surface into the seabed below it, scanning with the OCEAN_FLOOR predicate, which ignores fluids.
        static int adjustForFluids(Object chunk, GameWorld world, int x, int z, int surfaceY) {
            if (chunk == null || surfaceY < world.getMinHeight()) {
                return surfaceY;
            }
            try {
                int minY = world.getMinHeight();
                // A waterlogged solid is not open ocean; only open fluid, or fluid under a thin cap such as ice, marks a water column.
                boolean openFluid = isFluidAt(chunk, x, surfaceY, z) && !isOccludingAt(chunk, x, surfaceY, z);
                boolean fluidColumn = openFluid || (surfaceY - 1 >= minY && isFluidAt(chunk, x, surfaceY - 1, z));
                if (!fluidColumn) {
                    return surfaceY;
                }
                // With an ice or snow cap OCEAN_FLOOR returns the cap, not the seabed, so only use it for open fluid.
                if (openFluid) {
                    int floorHeight = oceanFloorAt(chunk, x, z);
                    if (floorHeight != UNKNOWN) {
                        // ChunkAccess.getHeight answers with the floor block itself.
                        int floorY = floorHeight;
                        if (floorY < minY) {
                            return minY - 1;
                        }
                        // Validate the block the map points at before trusting it.
                        if (floorY <= surfaceY && isFloorAt(chunk, x, floorY, z)) {
                            return floorY;
                        }
                        // Stale or unusable OCEAN_FLOOR value: use the direct scan below.
                    }
                }
                for (int y = surfaceY - 1; y >= minY; y--) {
                    if (isFloorAt(chunk, x, y, z)) {
                        return y;
                    }
                }
                // Fluid-only column: no terrain to hide.
                return minY - 1;
            } catch (Throwable throwable) {
                return surfaceY;
            }
        }

        // Whether OCEAN_FLOOR would stop on this block (solid ground, never fluid).
        private static boolean isFloorAt(Object chunk, int x, int y, int z) {
            if (chunk instanceof TestChunk test) {
                return test.solid(x, y, z);
            }
            Object state = stateAt(chunk, x, y, z);
            if (state == null) {
                return false;
            }
            Predicate<Object> floor = OCEAN_FLOOR_PREDICATE;
            if (floor != null) {
                return floor.test(state);
            }
            // No server predicate: a block that occludes and holds no fluid.
            return !isFluidAt(chunk, x, y, z) && isOccludingAt(chunk, x, y, z);
        }

        private static boolean isOccludingAt(Object chunk, int x, int y, int z) {
            if (chunk instanceof TestChunk test) {
                return test.solid(x, y, z);
            }
            if (OCCLUDES == null) {
                // Unknown shape: treat as solid; fluid below still marks open water.
                return true;
            }
            try {
                Object state = stateAt(chunk, x, y, z);
                return state != null && (boolean) OCCLUDES.invokeExact(state);
            } catch (Throwable throwable) {
                return true;
            }
        }

        private static boolean isFluidAt(Object chunk, int x, int y, int z) {
            if (chunk instanceof TestChunk test) {
                return test.fluid(x, y, z);
            }
            Object state = stateAt(chunk, x, y, z);
            if (state == null) {
                return false;
            }
            if (FLUID != null && FLUID_EMPTY != null) {
                try {
                    Object fluid = (Object) FLUID.invokeExact(state);
                    return fluid != null && !(boolean) FLUID_EMPTY.invokeExact(fluid);
                } catch (Throwable ignored) {
                    // Fall through to the name test.
                }
            }
            return BlockStates.has(state, BlockStates.FLUID);
        }

        // Whether the surface is soil, checking the top block and a few blocks below it through air.
        static boolean isSoftSurface(Object chunk, int x, int z, int surfaceY, int minY) {
            // The top block is what a fluid-adjusted seabed reports, so a sand floor stays real.
            if (surfaceY >= minY && (flagsAt(chunk, x, surfaceY, z) & BlockStates.SOFT_SURFACE) != 0) {
                return true;
            }
            for (int depth = 1; depth <= 4; depth++) {
                int y = surfaceY - depth;
                if (y < minY) {
                    break;
                }
                int flags = flagsAt(chunk, x, y, z);
                if (flags == 0 && !known(chunk, x, y, z)) {
                    // Unreadable: assume soil. Keeping too much surface real never exposes buried blocks.
                    return true;
                }
                if ((flags & BlockStates.SOFT_SURFACE) != 0) {
                    return true;
                }
                if ((flags & BlockStates.AIR) == 0) {
                    return false;
                }
            }
            return false;
        }

        private static Object stateAt(Object chunk, int x, int y, int z) {
            return NmsBlockReader.stateAt(chunk, x, y, z);
        }

        // The block-state flags (BlockStates) of a block; 0 when it cannot be read.
        private static int flagsAt(Object chunk, int x, int y, int z) {
            if (chunk instanceof TestChunk test) {
                return test.flags(x, y, z);
            }
            return BlockStates.flagsOf(stateAt(chunk, x, y, z));
        }

        // Whether the MOTION_BLOCKING_NO_LEAVES height map counts a block: it blocks motion or holds fluid, and is no leaf.
        private static boolean countsAsSurface(Object chunk, int x, int y, int z) {
            if (chunk instanceof TestChunk test) {
                return test.countsAsSurface(x, y, z);
            }
            Predicate<Object> predicate = SURFACE_PREDICATE;
            Object state = predicate == null ? null : stateAt(chunk, x, y, z);
            return state == null || predicate.test(state);
        }

        // Whether the block can be read at all (a block with no flags is still a known block).
        private static boolean known(Object chunk, int x, int y, int z) {
            return chunk instanceof TestChunk || stateAt(chunk, x, y, z) != null;
        }
    }

    // Why column surfaces cannot be read on this server, or null (start-up self-check).
    public static String surfaceProblem() {
        return Nms.problem();
    }

    // The packet's own height map: the client's exact terrain snapshot, safe to read on the Netty thread.
    private static final class PacketHeights {

        private static final Method GET_HEIGHTMAPS;
        private static final Object MOTION_BLOCKING_NO_LEAVES;
        private static final int INDEX_MODE; // 0 = x + z*16, 1 = x*16 + z

        static {
            Method getHeightmaps = null;
            Object motionBlocking = null;
            int indexMode = -1;
            try {
                Class<?> dataClass = Mappings.forName("net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData");
                getHeightmaps = Mappings.method(dataClass, "getHeightmaps");
                Class<?> types = Mappings.forName("net.minecraft.world.level.levelgen.Heightmap$Types");
                motionBlocking = Mappings.field(types, "MOTION_BLOCKING_NO_LEAVES").get(null);
                Class<?> heightmap = Mappings.forName("net.minecraft.world.level.levelgen.Heightmap");
                Method getIndex = Mappings.declaredMethod(heightmap, "getIndex", int.class, int.class);
                getIndex.setAccessible(true);
                int oneZero = (Integer) getIndex.invoke(null, 1, 0);
                int zeroOne = (Integer) getIndex.invoke(null, 0, 1);
                if (oneZero == 1 && zeroOne == 16) {
                    indexMode = 0;
                } else if (oneZero == 16 && zeroOne == 1) {
                    indexMode = 1;
                }
            } catch (Throwable ignored) {
                // Unknown layout: fall back to the live height map.
            }
            GET_HEIGHTMAPS = getHeightmaps;
            MOTION_BLOCKING_NO_LEAVES = motionBlocking;
            INDEX_MODE = indexMode;
        }

        private PacketHeights() {}

        // The raw MOTION_BLOCKING_NO_LEAVES array, or null if the packet has none.
        static long[] raw(Object chunkData) {
            if (chunkData == null || GET_HEIGHTMAPS == null || MOTION_BLOCKING_NO_LEAVES == null) {
                return null;
            }
            try {
                Object value = GET_HEIGHTMAPS.invoke(chunkData);
                if (!(value instanceof Map<?, ?> heightmaps)) {
                    return null;
                }
                Object raw = heightmaps.get(MOTION_BLOCKING_NO_LEAVES);
                return raw instanceof long[] array ? array : null;
            } catch (Throwable throwable) {
                return null;
            }
        }

        // Whether the raw array is long enough for all 256 packed columns.
        static boolean fits(long[] raw, int bits) {
            if (raw == null || bits <= 0) {
                return false;
            }
            int valuesPerLong = 64 / bits;
            if (valuesPerLong <= 0) {
                return false;
            }
            int needed = (256 + valuesPerLong - 1) / valuesPerLong;
            return raw.length >= needed;
        }

        // The bits per packed height value, or -1 when this world height cannot be packed.
        static int bits(int worldHeight) {
            if (worldHeight <= 0) {
                return -1;
            }
            long needed = (long) worldHeight + 1L;
            int bits = 0;
            while (bits < 32 && (1L << bits) < needed) {
                bits++;
            }
            return bits >= 32 ? -1 : bits;
        }

        // Decodes one packed height; -1 if the array is too short for the layout.
        static int decode(long[] raw, int bits, int x, int z) {
            if (bits <= 0 || INDEX_MODE < 0) {
                return -1;
            }
            int index = INDEX_MODE == 0 ? x + z * 16 : x * 16 + z;
            int valuesPerLong = 64 / bits;
            int longIndex = index / valuesPerLong;
            if (longIndex < 0 || longIndex >= raw.length) {
                return -1;
            }
            int shift = (index % valuesPerLong) * bits;
            long mask = (1L << bits) - 1L;
            return (int) ((raw[longIndex] >>> shift) & mask);
        }
    }
}
