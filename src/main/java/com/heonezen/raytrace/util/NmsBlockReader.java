package com.heonezen.raytrace.util;

import org.bukkit.Material;
import org.bukkit.World;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

// Read-only block access that is safe on any thread.
public final class NmsBlockReader {

    private static final MethodType OBJ_TO_OBJ = MethodType.methodType(Object.class, Object.class);
    private static final MethodType CHUNK_AT = MethodType.methodType(Object.class, Object.class, int.class, int.class);
    private static final MethodType STATE_AT = MethodType.methodType(Object.class, Object.class, int.class, int.class, int.class);
    private static final MethodType OBJ_TO_BOOL = MethodType.methodType(boolean.class, Object.class);

    private static final MethodHandle GET_CHUNK_SOURCE;
    private static final MethodHandle GET_CHUNK_AT_IF_LOADED;
    private static final MethodHandle GET_BLOCK_STATE;
    private static final MethodHandle CAN_OCCLUDE;
    private static final Method GET_BUKKIT_MATERIAL;
    private static final boolean AVAILABLE;

    // Shape access for partial blocks: canOcclude() alone treats a stair as a full wall.
    private static final Method GET_SHAPE;
    private static final Method SHAPE_CLIP;
    private static final Method SHAPE_IS_EMPTY;
    private static final Method SHAPE_IS_FULL;
    private static final boolean SHAPE_FULL_STATIC;
    private static final Constructor<?> BLOCK_POS_CTOR;
    private static final Constructor<?> VEC3_CTOR;
    // VoxelShape#toAabbs and AABB bounds: partial shapes are cached as numbers and tested without allocation.
    private static final Method SHAPE_TO_AABBS;
    private static final java.lang.reflect.Field[] AABB_BOUNDS;
    private static final boolean SHAPES_AVAILABLE;
    private static final String SHAPE_FAILURE;

    private static final MethodHandle NO_HANDLE = MethodHandles.constant(Object.class, null);
    private static final ClassValue<MethodHandle> GET_HANDLE = new ClassValue<>() {
        @Override
        protected MethodHandle computeValue(Class<?> type) {
            try {
                return MethodHandles.publicLookup().unreflect(Mappings.method(type, "getHandle")).asType(OBJ_TO_OBJ);
            } catch (ReflectiveOperationException | RuntimeException exception) {
                return NO_HANDLE;
            }
        }
    };

    // Block states are immutable singletons, so their classification can be cached.
    private static final ConcurrentHashMap<Object, Boolean> SENSITIVE_STATES = new ConcurrentHashMap<>();
    // The same goes for their Bukkit material: the reflective call is paid once per state.
    private static final ConcurrentHashMap<Object, Material> MATERIALS = new ConcurrentHashMap<>();
    // Per block state: its boxes (double[]), a VoxelShape, SEE_THROUGH, or Boolean.FALSE when the shape never matters.
    private static final ConcurrentHashMap<Object, Object> SHAPE_CACHE = new ConcurrentHashMap<>();
    // The cache's answer for a block the client draws see-through (glass panes, bars): it never blocks a sight line.
    private static final Object SEE_THROUGH = new Object();

    static {
        MethodHandle chunkSource = null;
        MethodHandle chunkAt = null;
        MethodHandle getBlockState = null;
        MethodHandle canOcclude = null;
        Method getMaterial = null;
        try {
            MethodHandles.Lookup lookup = MethodHandles.publicLookup();
            Class<?> levelClass = Mappings.forName("net.minecraft.server.level.ServerLevel");
            chunkSource = lookup.unreflect(Mappings.method(levelClass, "getChunkSource")).asType(OBJ_TO_OBJ);
            Class<?> sourceClass = Mappings.forName("net.minecraft.server.level.ServerChunkCache");
            chunkAt = lookup.unreflect(Mappings.method(sourceClass, "getChunkAtIfLoadedImmediately", int.class, int.class)).asType(CHUNK_AT);
            Class<?> chunkClass = Mappings.forName("net.minecraft.world.level.chunk.LevelChunk");
            getBlockState = lookup.unreflect(Mappings.method(chunkClass, "getBlockState", int.class, int.class, int.class)).asType(STATE_AT);
            Class<?> stateClass = Mappings.forName("net.minecraft.world.level.block.state.BlockState");
            try {
                // canOcclude() is inherited from BlockBehaviour$BlockStateBase.
                canOcclude = lookup.unreflect(Mappings.method(stateClass, "canOcclude")).asType(OBJ_TO_BOOL);
            } catch (ReflectiveOperationException ignored) {
                // Fall back to Paper's material accessor below.
            }
            try {
                getMaterial = Mappings.method(stateClass, "getBukkitMaterial");
            } catch (NoSuchMethodException ignored) {
                // Paper-only accessor; canOcclude normally works without it.
            }
        } catch (Throwable ignored) {
            // NMS not reachable: treat every block as clear instead of touching Bukkit from Netty.
        }
        GET_CHUNK_SOURCE = chunkSource;
        GET_CHUNK_AT_IF_LOADED = chunkAt;
        GET_BLOCK_STATE = getBlockState;
        CAN_OCCLUDE = canOcclude;
        GET_BUKKIT_MATERIAL = getMaterial;
        AVAILABLE = chunkSource != null && chunkAt != null && getBlockState != null && (canOcclude != null || getMaterial != null);

        Method shapeMethod = null;
        Method clipMethod = null;
        Method emptyMethod = null;
        Method fullMethod = null;
        Constructor<?> posCtor = null;
        Constructor<?> vecCtor = null;
        String shapeFailure = null;
        try {
            Class<?> blockGetter = Mappings.forName("net.minecraft.world.level.BlockGetter");
            Class<?> blockPos = Mappings.forName("net.minecraft.core.BlockPos");
            Class<?> stateClass = Mappings.forName("net.minecraft.world.level.block.state.BlockState");
            try {
                shapeMethod = Mappings.method(stateClass, "getShape", blockGetter, blockPos);
                shapeMethod.setAccessible(true);
            } catch (Throwable failure) {
                shapeFailure = "BlockState.getShape " + failure;
            }
            Class<?> shapeClass = Mappings.forName("net.minecraft.world.phys.shapes.VoxelShape");
            Class<?> vec3 = Mappings.forName("net.minecraft.world.phys.Vec3");
            clipMethod = Mappings.method(shapeClass, "clip", vec3, vec3, blockPos);
            clipMethod.setAccessible(true);
            emptyMethod = Mappings.method(shapeClass, "isEmpty");
            emptyMethod.setAccessible(true);
            fullMethod = fullShapeMethod(shapeClass);
            fullMethod.setAccessible(true);
            vecCtor = vec3.getConstructor(double.class, double.class, double.class);
            vecCtor.setAccessible(true);
            posCtor = blockPos.getConstructor(int.class, int.class, int.class);
            posCtor.setAccessible(true);
        } catch (Throwable ignored) {
            // Shape access unavailable on this version: keep the canOcclude() behaviour.
            if (shapeFailure == null) {
                shapeFailure = "shape lookup " + ignored;
            }
        }
        Method toAabbs = null;
        java.lang.reflect.Field[] bounds = null;
        try {
            Class<?> shapeClass = Mappings.forName("net.minecraft.world.phys.shapes.VoxelShape");
            Class<?> aabb = Mappings.forName("net.minecraft.world.phys.AABB");
            Method candidate = Mappings.method(shapeClass, "toAabbs");
            java.lang.reflect.Field[] fields = new java.lang.reflect.Field[6];
            String[] names = {"minX", "minY", "minZ", "maxX", "maxY", "maxZ"};
            for (int i = 0; i < names.length; i++) {
                fields[i] = Mappings.field(aabb, names[i]);
                if (fields[i].getType() != double.class) {
                    throw new NoSuchFieldException(names[i] + " is not a double");
                }
            }
            toAabbs = candidate;
            bounds = fields;
        } catch (Throwable ignored) {
            // The reflective clip() below stays in use.
        }
        SHAPE_TO_AABBS = toAabbs;
        AABB_BOUNDS = bounds;
        GET_SHAPE = shapeMethod;
        SHAPE_CLIP = clipMethod;
        SHAPE_IS_EMPTY = emptyMethod;
        SHAPE_IS_FULL = fullMethod;
        SHAPE_FULL_STATIC = fullMethod != null && java.lang.reflect.Modifier.isStatic(fullMethod.getModifiers());
        BLOCK_POS_CTOR = posCtor;
        VEC3_CTOR = vecCtor;
        SHAPES_AVAILABLE = shapeMethod != null && clipMethod != null && emptyMethod != null && fullMethod != null && posCtor != null && vecCtor != null;
        SHAPE_FAILURE = SHAPES_AVAILABLE ? null : shapeFailure;
    }

    private NmsBlockReader() {}

    // "Is this shape a full cube": isCubeLike (26.x), isFullBlock/isFullCube, else the static Block.isShapeFullBlock (1.20.5+).
    private static Method fullShapeMethod(Class<?> shapeClass) throws ReflectiveOperationException {
        for (String name : new String[]{"isCubeLike", "isFullBlock", "isFullCube"}) {
            try {
                return Mappings.declaredMethod(shapeClass, name);
            } catch (NoSuchMethodException ignored) {
                // next name
            }
        }
        return Mappings.method(Mappings.forName("net.minecraft.world.level.block.Block"), "isShapeFullBlock", shapeClass);
    }

    // Whether direct server block reads work on this server.
    public static boolean available() {
        return AVAILABLE;
    }

    // Whether partial-block shape raycasts (stairs, slabs) work on this server.
    public static boolean shapesAvailable() {
        return SHAPES_AVAILABLE;
    }

    // Which shape lookup failed, or null when shapes work.
    public static String shapeFailure() {
        return SHAPE_FAILURE;
    }

    // The server level behind a Bukkit world, or null. A plain field read: safe on every thread.
    public static Object levelOf(World world) {
        if (world == null) {
            return null;
        }
        try {
            MethodHandle getHandle = GET_HANDLE.get(world.getClass());
            return getHandle == NO_HANDLE ? null : (Object) getHandle.invokeExact((Object) world);
        } catch (Throwable throwable) {
            return null;
        }
    }

    // The chunk source (the object that hands out loaded chunks) of a world, or null.
    public static Object chunkSource(World world) {
        if (!AVAILABLE || world == null) {
            return null;
        }
        try {
            MethodHandle getHandle = GET_HANDLE.get(world.getClass());
            if (getHandle == NO_HANDLE) {
                return null;
            }
            Object level = (Object) getHandle.invokeExact((Object) world);
            return level == null ? null : (Object) GET_CHUNK_SOURCE.invokeExact(level);
        } catch (Throwable throwable) {
            return null;
        }
    }

    // The loaded chunk from a chunk source, or null; never loads one.
    public static Object chunkAt(Object chunkSource, int chunkX, int chunkZ) {
        if (chunkSource == null) {
            return null;
        }
        try {
            return (Object) GET_CHUNK_AT_IF_LOADED.invokeExact(chunkSource, chunkX, chunkZ);
        } catch (Throwable throwable) {
            return null;
        }
    }

    // Returns the loaded server chunk, or null; never loads one.
    public static Object chunkAt(World world, int chunkX, int chunkZ) {
        return chunkAt(chunkSource(world), chunkX, chunkZ);
    }

    // The block state at these coordinates inside the given chunk, or null.
    public static Object stateAt(Object chunk, int x, int y, int z) {
        if (chunk == null || !AVAILABLE) {
            return null;
        }
        try {
            return (Object) GET_BLOCK_STATE.invokeExact(chunk, x, y, z);
        } catch (Throwable throwable) {
            return null;
        }
    }

    // Section access for the open-air test, set up on first use.
    private static final class Sections {
        static final MethodHandle INDEX;
        static final MethodHandle SECTION;
        static final MethodHandle ONLY_AIR;

        static {
            MethodHandle index = null;
            MethodHandle section = null;
            MethodHandle onlyAir = null;
            try {
                MethodHandles.Lookup lookup = MethodHandles.publicLookup();
                Class<?> chunkClass = Mappings.forName("net.minecraft.world.level.chunk.LevelChunk");
                Class<?> sectionClass = Mappings.forName("net.minecraft.world.level.chunk.LevelChunkSection");
                index = lookup.unreflect(Mappings.method(chunkClass, "getSectionIndex", int.class)).asType(MethodType.methodType(int.class, Object.class, int.class));
                section = lookup.unreflect(Mappings.method(chunkClass, "getSection", int.class)).asType(MethodType.methodType(Object.class, Object.class, int.class));
                onlyAir = lookup.unreflect(Mappings.method(sectionClass, "hasOnlyAir")).asType(OBJ_TO_BOOL);
            } catch (Throwable ignored) {
                // Not on this version: the open-air test reads the blocks instead.
            }
            INDEX = index;
            SECTION = section;
            ONLY_AIR = onlyAir;
        }
    }

    // The game's light update, built from a level's light engine as the server builds it.
    private static final class LightUpdates {
        static final Constructor<?> CHUNK_POS;
        static final Constructor<?> PACKET;
        // Before 1.20 the constructor takes a trailing "trust edges" flag.
        static final boolean TRUST_EDGES;

        static {
            Constructor<?> chunkPos = null;
            Constructor<?> packet = null;
            try {
                Class<?> positionClass = Mappings.forName("net.minecraft.world.level.ChunkPos");
                Class<?> packetClass = Mappings.forName("net.minecraft.network.protocol.game.ClientboundLightUpdatePacket");
                Class<?> engineClass = Mappings.forName("net.minecraft.world.level.lighting.LevelLightEngine");
                chunkPos = positionClass.getConstructor(int.class, int.class);
                try {
                    packet = packetClass.getConstructor(positionClass, engineClass, java.util.BitSet.class, java.util.BitSet.class);
                } catch (NoSuchMethodException older) {
                    packet = packetClass.getConstructor(positionClass, engineClass, java.util.BitSet.class, java.util.BitSet.class, boolean.class);
                }
            } catch (Throwable ignored) {
                // reported by lightUpdateProblem
            }
            CHUNK_POS = chunkPos;
            PACKET = packet;
            TRUST_EDGES = packet != null && packet.getParameterCount() == 5;
        }
    }

    // Why light updates cannot be built, or null.
    public static String lightUpdateProblem() {
        if (LightUpdates.CHUNK_POS == null) {
            return "the ChunkPos(int, int) constructor was not found";
        }
        return LightUpdates.PACKET == null ? "the ClientboundLightUpdatePacket(ChunkPos, LevelLightEngine, BitSet, BitSet) constructor was not found" : null;
    }

    // The game's light update for some light sections of a loaded chunk (bit i is light section i, the lowest one lying below the
    // world), both layers, as the server has them now; null when it cannot be built. On the thread that owns the chunk.
    public static Object lightUpdatePacket(World world, int chunkX, int chunkZ, java.util.BitSet sections) {
        if (LightUpdates.PACKET == null || LightUpdates.CHUNK_POS == null) {
            return null;
        }
        Object level = levelOf(world);
        Object engine = level == null ? null : com.heonezen.raytrace.protocol.NativeProtocol.invokeIfPresent(level, "getLightEngine");
        if (engine == null) {
            return null;
        }
        try {
            Object position = LightUpdates.CHUNK_POS.newInstance(chunkX, chunkZ);
            return LightUpdates.TRUST_EDGES ? LightUpdates.PACKET.newInstance(position, engine, sections, sections, Boolean.TRUE) : LightUpdates.PACKET.newInstance(position, engine, sections, sections);
        } catch (Throwable throwable) {
            return null;
        }
    }

    private static final class BlockEntities {
        static final MethodHandle HAS_BLOCK_ENTITY;
        static final MethodHandle BLOCK_ENTITIES;
        static final Constructor<?> POSITION;

        static {
            MethodHandle hasBlockEntity;
            MethodHandle blockEntities = null;
            Constructor<?> position = null;
            try {
                MethodHandles.Lookup lookup = MethodHandles.publicLookup();
                Class<?> stateClass = Mappings.forName("net.minecraft.world.level.block.state.BlockState");
                Class<?> chunkClass = Mappings.forName("net.minecraft.world.level.chunk.LevelChunk");
                hasBlockEntity = lookup.unreflect(Mappings.method(stateClass, "hasBlockEntity")).asType(OBJ_TO_BOOL);
                blockEntities = lookup.unreflect(Mappings.method(chunkClass, "getBlockEntities")).asType(OBJ_TO_OBJ);
                position = Mappings.forName("net.minecraft.core.BlockPos").getConstructor(int.class, int.class, int.class);
            } catch (Throwable ignored) {
                hasBlockEntity = null;
            }
            HAS_BLOCK_ENTITY = hasBlockEntity;
            BLOCK_ENTITIES = blockEntities;
            POSITION = position;
        }
    }

    public static boolean hasBlockEntity(Object state) {
        if (state == null || BlockEntities.HAS_BLOCK_ENTITY == null) {
            return false;
        }
        try {
            return (boolean) BlockEntities.HAS_BLOCK_ENTITY.invokeExact(state);
        } catch (Throwable throwable) {
            return false;
        }
    }

    public static Object blockEntityUpdatePacket(Object chunk, int x, int y, int z) {
        if (chunk == null || BlockEntities.BLOCK_ENTITIES == null || BlockEntities.POSITION == null) {
            return null;
        }
        try {
            Object map = (Object) BlockEntities.BLOCK_ENTITIES.invokeExact(chunk);
            if (!(map instanceof java.util.Map<?, ?> entities)) {
                return null;
            }
            Object blockEntity = entities.get(BlockEntities.POSITION.newInstance(x, y, z));
            return blockEntity == null ? null : com.heonezen.raytrace.protocol.NativeProtocol.invokeIfPresent(blockEntity, "getUpdatePacket");
        } catch (Throwable throwable) {
            return null;
        }
    }

    // Why the server's own "section is all air" count cannot be used, or null when it can (start-up self-check): rays, sight lines
    // and the open-air fill skip empty sections with it, and without it they read every block of them.
    public static String airSectionProblem(World world, int chunkX, int chunkZ) {
        if (!AVAILABLE) {
            return "the server's chunks cannot be read directly";
        }
        if (Sections.ONLY_AIR == null || Sections.SECTION == null || Sections.INDEX == null) {
            return "LevelChunkSection.hasOnlyAir, LevelChunk.getSection or getSectionIndex was not found";
        }
        Object chunk = chunkAt(world, chunkX, chunkZ);
        if (chunk == null) {
            // Nothing loaded to try it on: not a failure.
            return null;
        }
        // The topmost section of a world is open sky almost everywhere; the lowest one is never air in a normal world.
        boolean top = sectionHasOnlyAir(chunk, world.getMaxHeight() - 1);
        int surface = world.getHighestBlockYAt(chunkX << 4, chunkZ << 4);
        if (!top && surface < world.getMaxHeight() - 16) {
            return "the empty top section of chunk " + chunkX + "," + chunkZ + " does not read as air";
        }
        return null;
    }

    // Whether the 16 x 16 x 16 section holding this Y is nothing but air, as the server keeps count of it: a single call instead of
    // 4096 block reads. False when it is not, or when this server cannot tell.
    public static boolean sectionHasOnlyAir(Object chunk, int y) {
        if (chunk == null || Sections.ONLY_AIR == null) {
            return false;
        }
        try {
            Object section = (Object) Sections.SECTION.invokeExact(chunk, (int) Sections.INDEX.invokeExact(chunk, y));
            return section != null && (boolean) Sections.ONLY_AIR.invokeExact(section);
        } catch (Throwable throwable) {
            return false;
        }
    }

    // The server's air, cave air and void air states (each has exactly one), looked up once.
    private static volatile Object[] airStates;

    // Whether a block state is air of any kind: an identity check against the three air states, no map lookup.
    public static boolean isAirState(Object state) {
        Object[] air = airStates;
        if (air == null) {
            air = resolveAirStates();
            airStates = air;
        }
        for (Object candidate : air) {
            if (candidate == state) {
                return true;
            }
        }
        return false;
    }

    private static Object[] resolveAirStates() {
        java.util.List<Object> states = new java.util.ArrayList<>(3);
        for (Material material : new Material[]{Material.AIR, Material.CAVE_AIR, Material.VOID_AIR}) {
            try {
                // CraftBlockData#getState is the server's own state; without a running server nothing counts as air.
                org.bukkit.block.data.BlockData data = material.createBlockData();
                Object state = Mappings.method(data.getClass(), "getState").invoke(data);
                if (state != null) {
                    states.add(state);
                }
            } catch (Throwable throwable) {
                // not resolvable here
            }
        }
        return states.toArray();
    }

    // The Bukkit material of an NMS block state, or null when the accessor is unavailable.
    public static Material materialOf(Object state) {
        if (state == null || GET_BUKKIT_MATERIAL == null) {
            return null;
        }
        Material cached = MATERIALS.get(state);
        if (cached != null) {
            return cached;
        }
        try {
            Object material = GET_BUKKIT_MATERIAL.invoke(state);
            if (material instanceof Material value) {
                MATERIALS.putIfAbsent(state, value);
                return value;
            }
            return null;
        } catch (Throwable throwable) {
            return null;
        }
    }

    // Blocks that reveal something valuable when seen through a wall: ores, containers, spawners and similar block entities.
    public static boolean isSensitiveBlockState(Object state) {
        if (state == null) {
            return true;
        }
        Boolean cached = SENSITIVE_STATES.get(state);
        if (cached != null) {
            return cached;
        }
        boolean sensitive = isSensitiveMaterial(materialOf(state));
        SENSITIVE_STATES.putIfAbsent(state, sensitive);
        return sensitive;
    }

    // Null means unknown; masking unknown states is the safe choice.
    public static boolean isSensitiveMaterial(Material material) {
        if (material == null) {
            return true;
        }
        String name = material.name();
        if (name.endsWith("_ORE") || name.endsWith("SHULKER_BOX")) {
            return true;
        }
        return SENSITIVE_NAMES.contains(name);
    }

    // Glass panes of every colour ("GLASS_PANE", "RED_STAINED_GLASS_PANE") and bars ("IRON_BARS", "WAXED_COPPER_BARS"): the client
    // draws them see-through. Doors and trapdoors are partial blocks too, but drawn solid, so they keep hiding what is behind them.
    // The same rule as the mods' BlockStates.isSeeThroughName.
    public static boolean isSeeThrough(Material material) {
        String name = material.name();
        return name.endsWith("_PANE") || name.endsWith("_BARS");
    }

    // By name: trial spawners, vaults, decorated pots and suspicious blocks do not exist on every version.
    private static final java.util.Set<String> SENSITIVE_NAMES = java.util.Set.of("ANCIENT_DEBRIS", "CHEST", "TRAPPED_CHEST", "BARREL", "ENDER_CHEST", "HOPPER", "DISPENSER", "DROPPER", "FURNACE", "BLAST_FURNACE", "SMOKER", "BREWING_STAND", "BEACON", "ENCHANTING_TABLE", "SPAWNER", "TRIAL_SPAWNER", "VAULT", "DECORATED_POT", "SUSPICIOUS_SAND", "SUSPICIOUS_GRAVEL", "DRAGON_EGG", "RAW_IRON_BLOCK", "RAW_COPPER_BLOCK", "RAW_GOLD_BLOCK");
    // Whether a block state occludes sight.
    public static boolean occludes(Object state) {
        if (state == null) {
            return false;
        }
        try {
            if (CAN_OCCLUDE != null) {
                return (boolean) CAN_OCCLUDE.invokeExact(state);
            }
            Material material = materialOf(state);
            return material != null && material.isOccluding();
        } catch (Throwable throwable) {
            return false;
        }
    }
    // Whether the exact block state at these chunk-relative coordinates occludes sight.
    public static boolean isOccluding(Object chunk, int x, int y, int z) {
        if (!AVAILABLE || chunk == null) {
            return false;
        }
        return occludes(stateAt(chunk, x, y, z));
    }

    // The sight verdict for this voxel: the actual shape decides for partial shapes (stairs, slabs, fences, ...).
    public static boolean occludesRay(Object chunk, int worldX, int worldY, int worldZ, double ex, double ey, double ez, double tx, double ty, double tz) {
        if (!AVAILABLE || chunk == null) {
            return false;
        }
        Object state = stateAt(chunk, worldX & 15, worldY, worldZ & 15);
        if (state == null || isAirState(state)) {
            // Air, the commonest answer by far: no occlusion or shape lookup.
            return false;
        }
        if (!SHAPES_AVAILABLE) {
            return occludes(state);
        }
        Object shape = SHAPE_CACHE.get(state);
        if (shape == null) {
            // Never null: resolveShape answers Boolean.FALSE when the shape does not matter or cannot be read.
            Object resolved = resolveShape(chunk, state, worldX, worldY, worldZ);
            Object raced = SHAPE_CACHE.putIfAbsent(state, resolved);
            shape = raced != null ? raced : resolved;
        }
        if (shape == SEE_THROUGH) {
            // A glass pane or bars: the client draws it see-through, so it hides nothing.
            return false;
        }
        if (Boolean.FALSE.equals(shape)) {
            // Full cube (already covered by canOcclude()), empty, transparent, or shape lookup failed: keep the coarse verdict.
            return occludes(state);
        }
        if (shape instanceof double[] boxes) {
            return segmentHitsBoxes(boxes, worldX, worldY, worldZ, ex, ey, ez, tx, ty, tz);
        }
        try {
            Object start = VEC3_CTOR.newInstance(ex, ey, ez);
            Object end = VEC3_CTOR.newInstance(tx, ty, tz);
            Object pos = BLOCK_POS_CTOR.newInstance(worldX, worldY, worldZ);
            Object hit = SHAPE_CLIP.invoke(shape, start, end, pos);
            // Old versions return Optional; 26.x returns a nullable BlockHitResult.
            if (hit instanceof Optional) {
                return ((Optional<?>) hit).isPresent();
            }
            return hit != null;
        } catch (Throwable throwable) {
            return occludes(state);
        }
    }

    private static Object resolveShape(Object chunk, Object state, int worldX, int worldY, int worldZ) {
        Material material = materialOf(state);
        if (material != null && isSeeThrough(material)) {
            return SEE_THROUGH;
        }
        try {
            Object pos = BLOCK_POS_CTOR.newInstance(worldX, worldY, worldZ);
            Object shape = GET_SHAPE.invoke(state, chunk, pos);
            if (shape == null) {
                return Boolean.FALSE;
            }
            boolean full = (Boolean) (SHAPE_FULL_STATIC ? SHAPE_IS_FULL.invoke(null, shape) : SHAPE_IS_FULL.invoke(shape));
            if ((Boolean) SHAPE_IS_EMPTY.invoke(shape) || full) {
                // Air never blocks; full cubes are covered by canOcclude(), so glass stays see-through.
                return Boolean.FALSE;
            }
            // Every other partial shape blocks rays only with its solid boxes.
            double[] boxes = boxesOf(shape);
            return boxes != null ? boxes : shape;
        } catch (Throwable throwable) {
            return Boolean.FALSE;
        }
    }

    // The shape's boxes as {minX, minY, minZ, maxX, maxY, maxZ} groups, or null (the reflective clip is used then).
    private static double[] boxesOf(Object shape) {
        if (SHAPE_TO_AABBS == null || AABB_BOUNDS == null) {
            return null;
        }
        try {
            Object value = SHAPE_TO_AABBS.invoke(shape);
            if (!(value instanceof java.util.List<?> list) || list.isEmpty()) {
                return null;
            }
            double[] boxes = new double[list.size() * 6];
            int index = 0;
            for (Object box : list) {
                for (java.lang.reflect.Field bound : AABB_BOUNDS) {
                    boxes[index++] = bound.getDouble(box);
                }
            }
            return boxes;
        } catch (Throwable throwable) {
            return null;
        }
    }

    // Whether the segment from (sx, sy, sz) to (tx, ty, tz) touches any of the boxes placed at this block.
    public static boolean segmentHitsBoxes(double[] boxes, int blockX, int blockY, int blockZ, double sx, double sy, double sz, double tx, double ty, double tz) {
        double dx = tx - sx;
        double dy = ty - sy;
        double dz = tz - sz;
        for (int i = 0; i + 5 < boxes.length; i += 6) {
            double enter = 0.0;
            double exit = 1.0;
            for (int axis = 0; axis < 3; axis++) {
                double start = axis == 0 ? sx : (axis == 1 ? sy : sz);
                double delta = axis == 0 ? dx : (axis == 1 ? dy : dz);
                int offset = axis == 0 ? blockX : (axis == 1 ? blockY : blockZ);
                double min = offset + boxes[i + axis];
                double max = offset + boxes[i + 3 + axis];
                if (Math.abs(delta) < 1.0e-12) {
                    if (start < min || start > max) {
                        exit = -1.0;
                        break;
                    }
                    continue;
                }
                double near = (min - start) / delta;
                double far = (max - start) / delta;
                if (near > far) {
                    double swap = near;
                    near = far;
                    far = swap;
                }
                enter = Math.max(enter, near);
                exit = Math.min(exit, far);
                if (enter > exit) {
                    break;
                }
            }
            if (enter <= exit) {
                return true;
            }
        }
        return false;
    }
}
