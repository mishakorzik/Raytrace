package com.heonezen.raytrace.engine;

import com.heonezen.raytrace.util.Mappings;
import com.heonezen.raytrace.config.WorldSettings;
import com.heonezen.raytrace.util.NmsBlockReader;
import org.bukkit.Chunk;
import org.bukkit.HeightMap;
import org.bukkit.Material;
import org.bukkit.World;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

// Lowers the configured masking ceiling to each column's real surface.
public final class SurfaceHeights {

    // A surface height that could not be read.
    static final int UNKNOWN = Integer.MIN_VALUE;

    // Surface materials treated as soil: the walkable layer that stays real under the surface buffer.
    // Listed by name: MUD and the mangrove blocks do not exist before 1.19. The same list as the mods' BlockStates.SOFT_SURFACE_NAMES.
    private static final Set<Material> SOFT_SURFACE_BLOCKS = materials("DIRT", "GRASS_BLOCK", "PODZOL", "MYCELIUM", "COARSE_DIRT", "ROOTED_DIRT", "MUD", "SAND", "RED_SAND", "GRAVEL", "CLAY", "SNOW", "SNOW_BLOCK", "POWDER_SNOW", "ICE", "PACKED_ICE", "BLUE_ICE", "MAGMA_BLOCK", "SOUL_SAND", "SOUL_SOIL", "FARMLAND", "DIRT_PATH", "MOSS_BLOCK");
    private static final Set<Material> WOODY_BLOCKS = materials("BAMBOO", "BAMBOO_BLOCK", "MANGROVE_ROOTS", "MUDDY_MANGROVE_ROOTS", "MUSHROOM_STEM", "CACTUS");

    private SurfaceHeights() {}

    // The materials of these names that this server has.
    private static Set<Material> materials(String... names) {
        Set<Material> result = java.util.EnumSet.noneOf(Material.class);
        for (String name : names) {
            Material material = Material.getMaterial(name);
            if (material != null) {
                result.add(material);
            }
        }
        return result;
    }

    // What a surface is looked through to the ground below, per material ordinal, worked out once from the names instead of on every
    // call: wood and leaves, so trees leave no fake-stone pillar, and see-through blocks (bars, panes), so what stands under a cage or
    // a pane roof - the fire and crystal on an End pillar - is not taken for underground and hidden, while it is in plain view and
    // its light shines out through them.
    private static final boolean[] COVER = coverTable();

    private static boolean[] coverTable() {
        Material[] all = Material.values();
        boolean[] table = new boolean[all.length];
        for (Material material : all) {
            String name = material.name();
            table[material.ordinal()] = name.endsWith("_LOG") || name.endsWith("_WOOD") || name.endsWith("_STEM") || name.endsWith("_HYPHAE") || name.endsWith("_LEAVES") || WOODY_BLOCKS.contains(material)
                    || NmsBlockReader.isSeeThrough(material);
        }
        return table;
    }

    // Hard cutoff for one column.
    public static int hardCeiling(World world, WorldSettings worldSettings, int x, int z) {
        int configuredCeiling = Math.min(worldSettings.maskCeilingY(), world.getMaxHeight());
        int minY = world.getMinHeight();
        if (configuredCeiling <= minY || worldSettings.surfaceBuffer() < 0) {
            return configuredCeiling;
        }
        int chunkX = x >> 4;
        int chunkZ = z >> 4;
        Object chunk = Nms.chunkAt(world, chunkX, chunkZ);
        if (chunk != null) {
            int surfaceY = Nms.surfaceY(chunk, world, x & 15, z & 15);
            if (surfaceY == UNKNOWN) {
                return configuredCeiling;
            }
            return resolveHardCeiling(configuredCeiling, minY, surfaceY);
        }
        // Another region's chunk (Folia) is not readable through Bukkit here: the flat ceiling hides everything below it.
        if (!com.heonezen.raytrace.compat.Scheduling.ownsChunk(world, chunkX, chunkZ) || !world.isChunkLoaded(chunkX, chunkZ)) {
            return configuredCeiling;
        }
        try {
            return resolveHardCeiling(configuredCeiling, minY, world.getHighestBlockYAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES));
        } catch (RuntimeException exception) {
            return configuredCeiling;
        }
    }

    public static long columnCeilings(World world, WorldSettings worldSettings, int x, int z) {
        int configuredCeiling = Math.min(worldSettings.maskCeilingY(), world.getMaxHeight());
        int minY = world.getMinHeight();
        int surfaceBuffer = worldSettings.surfaceBuffer();
        if (configuredCeiling <= minY || surfaceBuffer < 0) {
            return packCeilings(configuredCeiling, configuredCeiling);
        }
        int chunkX = x >> 4;
        int chunkZ = z >> 4;
        Object chunk = Nms.chunkAt(world, chunkX, chunkZ);
        if (chunk != null) {
            int surfaceY = Nms.surfaceY(chunk, world, x & 15, z & 15);
            if (surfaceY == UNKNOWN) {
                return packCeilings(configuredCeiling, configuredCeiling);
            }
            return packCeilings(resolveCeiling(configuredCeiling, minY, surfaceBuffer, chunk, x & 15, z & 15, surfaceY), resolveHardCeiling(configuredCeiling, minY, surfaceY));
        }
        if (!com.heonezen.raytrace.compat.Scheduling.ownsChunk(world, chunkX, chunkZ) || !world.isChunkLoaded(chunkX, chunkZ)) {
            return packCeilings(configuredCeiling, configuredCeiling);
        }
        int surfaceY;
        try {
            surfaceY = world.getHighestBlockYAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES);
        } catch (RuntimeException exception) {
            return packCeilings(configuredCeiling, configuredCeiling);
        }
        int hard = resolveHardCeiling(configuredCeiling, minY, surfaceY);
        int soil = surfaceY < minY ? hard : resolveCeiling(configuredCeiling, minY, surfaceBuffer, () -> isSoftSurface(world, chunkX, chunkZ, x, surfaceY, z), surfaceY);
        return packCeilings(Math.min(soil, hard), hard);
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
    public static int effectiveCeiling(World world, WorldSettings worldSettings, int x, int z) {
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
        int chunkX = x >> 4;
        int chunkZ = z >> 4;
        int localX = x & 15;
        int localZ = z & 15;

        // Fast path: the loaded chunk's primed height map.
        Object chunk = Nms.chunkAt(world, chunkX, chunkZ);
        if (chunk != null) {
            int surfaceY = Nms.surfaceY(chunk, world, localX, localZ);
            if (surfaceY == UNKNOWN) {
                // Unreadable surface: stay flat, which never exposes a block.
                return configuredCeiling;
            }
            return resolveCeiling(configuredCeiling, minY, surfaceBuffer, chunk, localX, localZ, surfaceY);
        }

        if (!com.heonezen.raytrace.compat.Scheduling.ownsChunk(world, chunkX, chunkZ) || !world.isChunkLoaded(chunkX, chunkZ)) {
            // Never force-load a chunk just to measure it; an unloaded chunk is not on screen, and another region's chunk
            // (Folia) is not readable here, so the flat ceiling is safe.
            return configuredCeiling;
        }

        int naturalSurfaceY;
        try {
            naturalSurfaceY = world.getHighestBlockYAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES);
        } catch (RuntimeException exception) {
            // Not loaded, or no access off the tick thread: use the flat ceiling.
            return configuredCeiling;
        }
        if (naturalSurfaceY < minY) {
            return configuredCeiling;
        }

        // Bukkit fallback for servers where the NMS chunk is unreachable. Still correct on the region thread.
        return resolveCeiling(configuredCeiling, minY, surfaceBuffer, () -> isSoftSurface(world, chunkX, chunkZ, x, naturalSurfaceY, z), naturalSurfaceY);
    }

    // A chunk's per-column ceilings (soil buffer) and hard cutoffs (ores). fromTerrain false is a flat fallback, never cached.
    public record ChunkCeilings(int[] values, int[] oreValues, boolean fromTerrain) {}

    // Self-checks only: made-up per-column ceilings for a virtual world with no server level behind it.
    private static final Map<java.util.UUID, int[]> TEST_SURFACES = new ConcurrentHashMap<>();

    static void useTestSurfaces(World world, int[] surfaces) {
        if (surfaces == null) {
            TEST_SURFACES.remove(world.getUID());
        } else {
            TEST_SURFACES.put(world.getUID(), surfaces);
        }
    }

    // Per-column ceilings indexed by x * 16 + z; packet height map first, then the loaded chunk.
    public static ChunkCeilings ceilingsForChunk(World world, WorldSettings worldSettings, int chunkX, int chunkZ, Object chunkData) {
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
        if (!TEST_SURFACES.isEmpty()) {
            int[] test = TEST_SURFACES.get(world.getUID());
            if (test != null) {
                for (int i = 0; i < 256; i++) {
                    int surfaceY = test[i];
                    ceilings[i] = resolveCeiling(configuredCeiling, minY, surfaceBuffer, false, surfaceY);
                    oreCeilings[i] = resolveHardCeiling(configuredCeiling, minY, surfaceY);
                }
                return new ChunkCeilings(ceilings, oreCeilings, true);
            }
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

    // The Bukkit-only variant of resolveCeiling, for servers without reachable NMS.
    private static int resolveCeiling(int configuredCeiling, int minY, int surfaceBuffer, java.util.function.BooleanSupplier softSurface, int surfaceY) {
        int naturalCeiling;
        if (surfaceBuffer > 0 && softSurface.getAsBoolean()) {
            naturalCeiling = surfaceY - surfaceBuffer + 1;
        } else {
            naturalCeiling = surfaceY;
        }
        return Math.min(configuredCeiling, Math.max(naturalCeiling, minY));
    }

    // Whether the surface is soil, checking the top block and a few blocks below it through air, exactly as Nms.isSoftSurface does.
    private static boolean isSoftSurface(World world, int chunkX, int chunkZ, int x, int surfaceY, int z) {
        try {
            Chunk chunk = world.getChunkAt(chunkX, chunkZ);
            // World.getHighestBlockYAt answers with the topmost block itself, not the free block above it.
            if (SOFT_SURFACE_BLOCKS.contains(chunk.getBlock(x & 15, surfaceY, z & 15).getType())) {
                return true;
            }
            int minY = world.getMinHeight();
            for (int depth = 1; depth <= 4; depth++) {
                int y = surfaceY - depth;
                if (y < minY) {
                    break;
                }
                Material deeper = chunk.getBlock(x & 15, y, z & 15).getType();
                if (SOFT_SURFACE_BLOCKS.contains(deeper)) {
                    return true;
                }
                if (deeper != Material.AIR && deeper != Material.CAVE_AIR) {
                    return false;
                }
            }
            return false;
        } catch (RuntimeException exception) {
            // Unreadable: assume soil. Keeping too much surface real never exposes buried blocks.
            return true;
        }
    }

    // Reflective access to the server's chunk height maps and block states.
    private static final class Nms {

        private static final Method GET_CHUNK_SOURCE;
        private static final Method GET_CHUNK_AT_IF_LOADED;
        private static final Object MOTION_BLOCKING_NO_LEAVES;
        private static final Object OCEAN_FLOOR;
        private static final Method GET_BLOCK_STATE;
        private static final Method GET_BUKKIT_MATERIAL;
        private static final Predicate<Object> SURFACE_PREDICATE;
        private static final Predicate<Object> OCEAN_FLOOR_PREDICATE;
        private static final boolean AVAILABLE;
        private static final Map<Class<?>, Method> GET_HANDLE = new ConcurrentHashMap<>();

        static {
            Method chunkSource = null;
            Method chunkAt = null;
            Class<?> heightmapTypes = null;
            Object motionBlocking = null;
            Object oceanFloorType = null;
            Method hasPrimed = null;
            Method getHeight = null;
            Method getBlockState = null;
            Method getMaterial = null;
            Method getFluidState = null;
            Method fluidIsEmpty = null;
            Method canOcclude = null;
            Predicate<Object> surfacePredicate = null;
            Predicate<Object> oceanFloorPredicate = null;
            try {
                Class<?> levelClass = Mappings.forName("net.minecraft.server.level.ServerLevel");
                chunkSource = Mappings.method(levelClass, "getChunkSource");
                Class<?> sourceClass = Mappings.forName("net.minecraft.server.level.ServerChunkCache");
                chunkAt = Mappings.method(sourceClass, "getChunkAtIfLoadedImmediately", int.class, int.class);
                heightmapTypes = Mappings.forName("net.minecraft.world.level.levelgen.Heightmap$Types");
                motionBlocking = Mappings.field(heightmapTypes, "MOTION_BLOCKING_NO_LEAVES").get(null);
                Class<?> chunkClass = Mappings.forName("net.minecraft.world.level.chunk.LevelChunk");
                hasPrimed = Mappings.method(chunkClass, "hasPrimedHeightmap", heightmapTypes);
                getHeight = Mappings.method(chunkClass, "getHeight", heightmapTypes, int.class, int.class);
                getBlockState = Mappings.method(chunkClass, "getBlockState", int.class, int.class, int.class);
                Class<?> stateClass = Mappings.forName("net.minecraft.world.level.block.state.BlockState");
                try {
                    getMaterial = Mappings.method(stateClass, "getBukkitMaterial");
                } catch (NoSuchMethodException ignored) {
                    // No Paper material accessor: treat the surface as soil (safe, nothing buried exposed).
                }
                try {
                    Object predicate = Mappings.method(heightmapTypes, "isOpaque").invoke(motionBlocking);
                    if (predicate instanceof Predicate<?> value) {
                        @SuppressWarnings("unchecked")
                        Predicate<Object> cast = (Predicate<Object>) value;
                        surfacePredicate = cast;
                    }
                } catch (Throwable ignored) {
                    // The direct block scan is only a fallback for an unprimed height map.
                }
                try {
                    // MOTION_BLOCKING_NO_LEAVES counts fluids and would report the water surface; OCEAN_FLOOR ignores fluids and gives the seabed.
                    oceanFloorType = Mappings.field(heightmapTypes, "OCEAN_FLOOR").get(null);
                    Object predicate = Mappings.method(heightmapTypes, "isOpaque").invoke(oceanFloorType);
                    if (predicate instanceof Predicate<?> value) {
                        @SuppressWarnings("unchecked")
                        Predicate<Object> cast = (Predicate<Object>) value;
                        oceanFloorPredicate = cast;
                    }
                } catch (Throwable ignored) {
                    // Without it, fluid columns keep their height-map surface.
                }
                try {
                    getFluidState = Mappings.method(stateClass, "getFluidState");
                    Class<?> fluidState = Mappings.forName("net.minecraft.world.level.material.FluidState");
                    fluidIsEmpty = Mappings.method(fluidState, "isEmpty");
                } catch (Throwable ignored) {
                    // The material fallback below still recognises water and lava.
                }
                try {
                    canOcclude = Mappings.method(stateClass, "canOcclude");
                } catch (NoSuchMethodException ignored) {
                    // Optional; only used to tell open fluid from a waterlogged solid surface.
                }
            } catch (Throwable ignored) {
                // NMS unreachable (e.g. a mocked World): accessors return null and callers fall back.
            }
            GET_CHUNK_SOURCE = chunkSource;
            GET_CHUNK_AT_IF_LOADED = chunkAt;
            MOTION_BLOCKING_NO_LEAVES = motionBlocking;
            OCEAN_FLOOR = oceanFloorType;
            GET_BLOCK_STATE = getBlockState;
            GET_BUKKIT_MATERIAL = getMaterial;
            SURFACE_PREDICATE = surfacePredicate;
            OCEAN_FLOOR_PREDICATE = oceanFloorPredicate;
            MethodHandle primedHandle;
            MethodHandle heightHandle;
            MethodHandle fluidHandle = null;
            MethodHandle fluidEmptyHandle = null;
            MethodHandle occludeHandle = null;
            try {
                // Exact-typed handles: no argument array and no boxing per call, unlike Method.invoke.
                MethodHandles.Lookup lookup = MethodHandles.publicLookup();
                primedHandle = hasPrimed == null ? null : lookup.unreflect(hasPrimed).asType(MethodType.methodType(boolean.class, Object.class, Object.class));
                heightHandle = getHeight == null ? null : lookup.unreflect(getHeight).asType(MethodType.methodType(int.class, Object.class, Object.class, int.class, int.class));
                fluidHandle = getFluidState == null ? null : lookup.unreflect(getFluidState).asType(MethodType.methodType(Object.class, Object.class));
                fluidEmptyHandle = fluidIsEmpty == null ? null : lookup.unreflect(fluidIsEmpty).asType(MethodType.methodType(boolean.class, Object.class));
                occludeHandle = canOcclude == null ? null : lookup.unreflect(canOcclude).asType(MethodType.methodType(boolean.class, Object.class));
            } catch (Throwable ignored) {
                primedHandle = null;
                heightHandle = null;
            }
            PRIMED = primedHandle;
            HEIGHT = heightHandle;
            FLUID = fluidHandle;
            FLUID_EMPTY = fluidEmptyHandle;
            OCCLUDES = occludeHandle;
            AVAILABLE = chunkSource != null && chunkAt != null && heightmapTypes != null && motionBlocking != null && primedHandle != null && heightHandle != null && getBlockState != null;
        }

        private static final MethodHandle PRIMED;
        private static final MethodHandle HEIGHT;
        private static final MethodHandle FLUID;
        private static final MethodHandle FLUID_EMPTY;
        private static final MethodHandle OCCLUDES;

        private Nms() {}

        // The already-loaded server chunk, or null if unavailable.
        static Object chunkAt(World world, int chunkX, int chunkZ) {
            if (!AVAILABLE) {
                return null;
            }
            if (NmsBlockReader.available()) {
                return NmsBlockReader.chunkAt(world, chunkX, chunkZ);
            }
            try {
                Method getHandle = GET_HANDLE.computeIfAbsent(world.getClass(), type -> {
                    try {
                        return Mappings.method(type, "getHandle");
                    } catch (ReflectiveOperationException exception) {
                        return null;
                    }
                });
                if (getHandle == null) {
                    return null;
                }
                Object level = getHandle.invoke(world);
                if (level == null) {
                    return null;
                }
                Object source = GET_CHUNK_SOURCE.invoke(level);
                return GET_CHUNK_AT_IF_LOADED.invoke(source, chunkX, chunkZ);
            } catch (Throwable throwable) {
                return null;
            }
        }

        // Whether a height map of this chunk is primed; false on failure.
        static boolean isPrimed(Object chunk, Object type) {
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
            if (OCEAN_FLOOR == null || !isPrimed(chunk, OCEAN_FLOOR)) {
                return UNKNOWN;
            }
            return heightAtPrimed(chunk, x, z, OCEAN_FLOOR);
        }

        // Real terrain surface of one column, or UNKNOWN: the primed height map, otherwise a direct block scan.
        static int surfaceY(Object chunk, World world, int x, int z) {
            return AVAILABLE ? surfaceY(chunk, world, x, z, isPrimed(chunk)) : UNKNOWN;
        }

        // The same, with the priming of the motion-blocking map already known (it is the same for every column of a chunk).
        static int surfaceY(Object chunk, World world, int x, int z, boolean primed) {
            if (!AVAILABLE) {
                return UNKNOWN;
            }
            if (primed) {
                int height = heightAtPrimed(chunk, x, z, MOTION_BLOCKING_NO_LEAVES);
                if (height != UNKNOWN) {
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
        static int adjustSurface(Object chunk, World world, int x, int z, int surfaceY) {
            return adjustForFluids(chunk, world, x, z, adjustForCover(chunk, world, x, z, surfaceY));
        }

        // Replaces a surface of cover with the ground below.
        private static int adjustForCover(Object chunk, World world, int x, int z, int surfaceY) {
            if (chunk == null) {
                return surfaceY;
            }
            try {
                int minY = world.getMinHeight();
                if (surfaceY < minY || surfaceY >= world.getMaxHeight()) {
                    return surfaceY;
                }
                if (!isCover(materialAt(chunk, x, surfaceY, z))) {
                    return surfaceY;
                }
                for (int y = surfaceY - 1; y >= minY; y--) {
                    Material material = materialAt(chunk, x, y, z);
                    if (material == null) {
                        // Unknown state: keep the height-map answer.
                        return surfaceY;
                    }
                    // Below the cover the height map's own rule again: what it does not count (fire, a torch) is looked past.
                    if (isCover(material) || material == Material.AIR || material == Material.CAVE_AIR || material == Material.VOID_AIR || !countsAsSurface(chunk, x, y, z)) {
                        continue;
                    }
                    return y;
                }
                return minY - 1;
            } catch (Throwable throwable) {
                return surfaceY;
            }
        }

        // Whether the MOTION_BLOCKING_NO_LEAVES height map counts a block: it blocks motion or holds fluid, and is no leaf.
        private static boolean countsAsSurface(Object chunk, int x, int y, int z) {
            Predicate<Object> predicate = SURFACE_PREDICATE;
            Object state = predicate == null ? null : stateAt(chunk, x, y, z);
            return state == null || predicate.test(state);
        }

        private static boolean isCover(Material material) {
            return material != null && COVER[material.ordinal()];
        }

        // Turns a fluid or ice-capped surface into the seabed below it, scanning with the OCEAN_FLOOR predicate, which ignores fluids.
        static int adjustForFluids(Object chunk, World world, int x, int z, int surfaceY) {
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
                        if (floorHeight < minY) {
                            return minY - 1;
                        }
                        // Validate the block the map points at before trusting it.
                        if (floorHeight <= surfaceY) {
                            if (OCEAN_FLOOR_PREDICATE == null) {
                                return floorHeight;
                            }
                            Object floorState = stateAt(chunk, x, floorHeight, z);
                            if (floorState != null && OCEAN_FLOOR_PREDICATE.test(floorState)) {
                                return floorHeight;
                            }
                        }
                        // Stale or unusable OCEAN_FLOOR value: use the direct scan below.
                    }
                }
                Predicate<Object> floor = OCEAN_FLOOR_PREDICATE;
                if (floor == null) {
                    // No server predicate: use the material test, never treating fluid as ground.
                    for (int y = surfaceY - 1; y >= minY; y--) {
                        Material material = materialAt(chunk, x, y, z);
                        if (material != null && material != Material.WATER && material != Material.LAVA && material != Material.BUBBLE_COLUMN && material.isSolid()) {
                            return y;
                        }
                    }
                    return minY - 1;
                }
                for (int y = surfaceY - 1; y >= minY; y--) {
                    Object state = stateAt(chunk, x, y, z);
                    if (state != null && floor.test(state)) {
                        return y;
                    }
                }
                // Fluid-only column: no terrain to hide.
                return minY - 1;
            } catch (Throwable throwable) {
                return surfaceY;
            }
        }

        private static boolean isOccludingAt(Object chunk, int x, int y, int z) {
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
            if (FLUID != null && FLUID_EMPTY != null) {
                try {
                    Object state = stateAt(chunk, x, y, z);
                    if (state != null) {
                        Object fluid = (Object) FLUID.invokeExact(state);
                        return fluid != null && !(boolean) FLUID_EMPTY.invokeExact(fluid);
                    }
                } catch (Throwable ignored) {
                    // Fall through to the material test.
                }
            }
            Material material = materialAt(chunk, x, y, z);
            return material == Material.WATER || material == Material.LAVA || material == Material.BUBBLE_COLUMN;
        }

        // Whether the surface is soil, checking the top block and a few blocks below it through air.
        static boolean isSoftSurface(Object chunk, int x, int z, int surfaceY, int minY) {
            // The top block is what a fluid-adjusted seabed reports, so a sand floor stays real.
            if (surfaceY >= minY) {
                Material top = materialAt(chunk, x, surfaceY, z);
                if (top != null && SOFT_SURFACE_BLOCKS.contains(top)) {
                    return true;
                }
            }
            for (int depth = 1; depth <= 4; depth++) {
                int y = surfaceY - depth;
                if (y < minY) {
                    break;
                }
                Material material = materialAt(chunk, x, y, z);
                if (material == null) {
                    return true;
                }
                if (SOFT_SURFACE_BLOCKS.contains(material)) {
                    return true;
                }
                if (material != Material.AIR && material != Material.CAVE_AIR) {
                    return false;
                }
            }
            return false;
        }

        private static Object stateAt(Object chunk, int x, int y, int z) {
            if (NmsBlockReader.available()) {
                return NmsBlockReader.stateAt(chunk, x, y, z);
            }
            try {
                return GET_BLOCK_STATE.invoke(chunk, x, y, z);
            } catch (Throwable throwable) {
                return null;
            }
        }

        private static Material materialAt(Object chunk, int x, int y, int z) {
            Object state = stateAt(chunk, x, y, z);
            if (state == null || GET_BUKKIT_MATERIAL == null) {
                return null;
            }
            // Cached per block state; the reflective call below is only the first-time path.
            Material known = NmsBlockReader.materialOf(state);
            if (known != null) {
                return known;
            }
            try {
                Object material = GET_BUKKIT_MATERIAL.invoke(state);
                return material instanceof Material ? (Material) material : null;
            } catch (Throwable throwable) {
                return null;
            }
        }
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
