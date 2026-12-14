package com.heonezen.raytrace.util;

import com.heonezen.raytrace.platform.BlockStates;
import com.heonezen.raytrace.platform.GameWorld;
import com.heonezen.raytrace.platform.Handles;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

// Read-only block access that is safe on any thread: block states are read straight from a loaded chunk's sections.
public final class NmsBlockReader {

    private static final MethodType OBJ_TO_OBJ = MethodType.methodType(Object.class, Object.class);
    private static final MethodType OBJ_TO_BOOL = MethodType.methodType(boolean.class, Object.class);

    // ChunkAccess#getSections, LevelHeightAccessor#getSectionIndex and LevelChunkSection#getBlockState(int, int, int): one block
    // read is an array access and a palette lookup, with no position object.
    private static final MethodHandle GET_SECTIONS;
    private static final MethodHandle SECTION_INDEX;
    private static final MethodHandle SECTION_STATE;
    private static final MethodHandle SECTION_ONLY_AIR;
    private static final MethodHandle CAN_OCCLUDE;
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

    // Per block state: its boxes (double[]), a VoxelShape, SEE_THROUGH, or Boolean.FALSE when the shape never matters.
    private static final ConcurrentHashMap<Object, Object> SHAPE_CACHE = new ConcurrentHashMap<>();
    // The cache's answer for a block the client draws see-through (glass panes, bars): it never blocks a sight line.
    private static final Object SEE_THROUGH = new Object();

    static {
        Class<?> chunkAccess = Handles.type("net.minecraft.world.level.chunk.ChunkAccess");
        Class<?> sectionClass = Handles.type("net.minecraft.world.level.chunk.LevelChunkSection");
        Class<?> stateBase = Handles.type("net.minecraft.world.level.block.state.BlockBehaviour$BlockStateBase");
        GET_SECTIONS = Handles.getter(chunkAccess, MethodType.methodType(Object[].class, Object.class), "getSections");
        SECTION_INDEX = Handles.virtual(chunkAccess, MethodType.methodType(int.class, Object.class, int.class), new Class<?>[]{int.class}, "getSectionIndex");
        SECTION_STATE = Handles.virtual(sectionClass, MethodType.methodType(Object.class, Object.class, int.class, int.class, int.class), new Class<?>[]{int.class, int.class, int.class}, "getBlockState");
        SECTION_ONLY_AIR = Handles.getter(sectionClass, OBJ_TO_BOOL, "hasOnlyAir");
        CAN_OCCLUDE = Handles.getter(stateBase, OBJ_TO_BOOL, "canOcclude");
        AVAILABLE = GET_SECTIONS != null && SECTION_INDEX != null && SECTION_STATE != null && CAN_OCCLUDE != null;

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
            try {
                shapeMethod = Mappings.anyMethod(stateBase, "getShape", blockGetter, blockPos);
            } catch (Throwable failure) {
                shapeFailure = "BlockState.getShape " + failure;
            }
            Class<?> shapeClass = Mappings.forName("net.minecraft.world.phys.shapes.VoxelShape");
            Class<?> vec3 = Mappings.forName("net.minecraft.world.phys.Vec3");
            clipMethod = Mappings.anyMethod(shapeClass, "clip", vec3, vec3, blockPos);
            emptyMethod = Mappings.anyMethod(shapeClass, "isEmpty");
            fullMethod = fullShapeMethod(shapeClass);
            fullMethod.setAccessible(true);
            vecCtor = vec3.getConstructor(double.class, double.class, double.class);
            posCtor = blockPos.getConstructor(int.class, int.class, int.class);
        } catch (Throwable failure) {
            // Shape access unavailable on this version: keep the canOcclude() behaviour.
            if (shapeFailure == null) {
                shapeFailure = "shape lookup " + failure;
            }
        }
        Method toAabbs = null;
        java.lang.reflect.Field[] bounds = null;
        try {
            Class<?> shapeClass = Mappings.forName("net.minecraft.world.phys.shapes.VoxelShape");
            Class<?> aabb = Mappings.forName("net.minecraft.world.phys.AABB");
            Method candidate = Mappings.anyMethod(shapeClass, "toAabbs");
            java.lang.reflect.Field[] fields = new java.lang.reflect.Field[6];
            String[] names = {"minX", "minY", "minZ", "maxX", "maxY", "maxZ"};
            for (int i = 0; i < names.length; i++) {
                fields[i] = Mappings.anyField(aabb, names[i]);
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

    // "Is this shape a full cube": isCubeLike (26.x), isFullBlock/isFullCube, else the static Block.isShapeFullBlock.
    private static Method fullShapeMethod(Class<?> shapeClass) throws ReflectiveOperationException {
        for (String name : new String[]{"isCubeLike", "isFullBlock", "isFullCube"}) {
            try {
                return Mappings.declaredMethod(shapeClass, name);
            } catch (NoSuchMethodException ignored) {
                // next name
            }
        }
        return Mappings.anyMethod(Mappings.forName("net.minecraft.world.level.block.Block"), "isShapeFullBlock", shapeClass);
    }

    // Whether direct block reads work on this server.
    public static boolean available() {
        return AVAILABLE;
    }

    // Why direct block reads do not work, or null.
    public static String problem() {
        if (AVAILABLE) {
            return GameWorld.chunkProblem();
        }
        return "ChunkAccess.getSections / getSectionIndex, LevelChunkSection.getBlockState or BlockState.canOcclude was not found";
    }

    // Whether partial-block shape raycasts (stairs, slabs) work on this server.
    public static boolean shapesAvailable() {
        return SHAPES_AVAILABLE;
    }

    // Which shape lookup failed, or null when shapes work.
    public static String shapeFailure() {
        return SHAPE_FAILURE;
    }

    // The server level behind a world, or null.
    public static Object levelOf(GameWorld world) {
        return world == null ? null : world.level();
    }

    // The object that hands out a world's loaded chunks (the world itself), or null when it has none.
    public static Object chunkSource(GameWorld world) {
        return !AVAILABLE || world == null || world.level() == null ? null : world;
    }

    // The loaded chunk from a chunk source, or null; never loads one.
    public static Object chunkAt(Object chunkSource, int chunkX, int chunkZ) {
        return chunkSource instanceof GameWorld world ? world.chunkAt(chunkX, chunkZ) : null;
    }

    // Returns the loaded server chunk, or null; never loads one.
    public static Object chunkAt(GameWorld world, int chunkX, int chunkZ) {
        return world == null ? null : world.chunkAt(chunkX, chunkZ);
    }

    // The block state at these coordinates inside the given chunk (x and z within the chunk, y absolute), or null; air outside
    // the world's height, like the server's own lookup.
    public static Object stateAt(Object chunk, int x, int y, int z) {
        if (chunk == null || !AVAILABLE) {
            return null;
        }
        try {
            Object[] sections = (Object[]) GET_SECTIONS.invokeExact(chunk);
            int index = (int) SECTION_INDEX.invokeExact(chunk, y);
            if (index < 0 || index >= sections.length) {
                return air();
            }
            Object section = sections[index];
            return section == null ? air() : (Object) SECTION_STATE.invokeExact(section, x & 15, y & 15, z & 15);
        } catch (Throwable throwable) {
            return null;
        }
    }

    private static Object air() {
        Object[] air = BlockStates.airStates();
        return air.length == 0 ? null : air[0];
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
                hasBlockEntity = Handles.getter(Handles.type("net.minecraft.world.level.block.state.BlockBehaviour$BlockStateBase"), OBJ_TO_BOOL, "hasBlockEntity");
                blockEntities = Handles.getter(Handles.type("net.minecraft.world.level.chunk.ChunkAccess"), OBJ_TO_OBJ, "getBlockEntities");
                if (blockEntities == null) {
                    blockEntities = Handles.getter(Handles.type("net.minecraft.world.level.chunk.LevelChunk"), OBJ_TO_OBJ, "getBlockEntities");
                }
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
    public static String airSectionProblem(GameWorld world, int chunkX, int chunkZ) {
        if (!AVAILABLE) {
            return "the server's chunks cannot be read directly";
        }
        if (SECTION_ONLY_AIR == null) {
            return "LevelChunkSection.hasOnlyAir was not found";
        }
        Object chunk = chunkAt(world, chunkX, chunkZ);
        if (chunk == null) {
            // Nothing loaded to try it on: not a failure.
            return null;
        }
        // The topmost section of a world is open sky almost everywhere; the lowest one is never air in a normal world.
        boolean top = sectionHasOnlyAir(chunk, world.getMaxHeight() - 1);
        boolean bottom = sectionHasOnlyAir(chunk, world.getMinHeight());
        if (!top && !anyBlockInTopSection(chunk, world.getMaxHeight() - 1)) {
            return "the empty top section of chunk " + chunkX + "," + chunkZ + " does not read as air";
        }
        if (bottom) {
            return "the bottom section of chunk " + chunkX + "," + chunkZ + " reads as air";
        }
        return null;
    }

    // Whether the section holding y has any block that is not air (read block by block).
    private static boolean anyBlockInTopSection(Object chunk, int y) {
        int baseY = y & ~15;
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                for (int dy = 0; dy < 16; dy++) {
                    if (!isAirState(stateAt(chunk, x, baseY + dy, z))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    // Whether the 16 x 16 x 16 section holding this Y is nothing but air, as the server keeps count of it: a single call instead of
    // 4096 block reads. False when it is not, or when this server cannot tell.
    public static boolean sectionHasOnlyAir(Object chunk, int y) {
        if (chunk == null || SECTION_ONLY_AIR == null || !AVAILABLE) {
            return false;
        }
        try {
            Object[] sections = (Object[]) GET_SECTIONS.invokeExact(chunk);
            int index = (int) SECTION_INDEX.invokeExact(chunk, y);
            if (index < 0 || index >= sections.length) {
                return false;
            }
            Object section = sections[index];
            return section != null && (boolean) SECTION_ONLY_AIR.invokeExact(section);
        } catch (Throwable throwable) {
            return false;
        }
    }

    // Whether a block state is air of any kind: an identity check against the three air states, no map lookup.
    public static boolean isAirState(Object state) {
        for (Object candidate : BlockStates.airStates()) {
            if (candidate == state) {
                return true;
            }
        }
        return false;
    }

    // Blocks that reveal something valuable when seen through a wall: ores, containers, spawners and similar block entities.
    public static boolean isSensitiveBlockState(Object state) {
        // Null means unknown; masking unknown states is the safe choice.
        return state == null || BlockStates.has(state, BlockStates.SENSITIVE);
    }

    // The same by material-style name; null means unknown and counts as sensitive.
    public static boolean isSensitiveMaterial(String material) {
        return material == null || (BlockStates.classify(material) & BlockStates.SENSITIVE) != 0;
    }

    // Whether a block state occludes sight.
    public static boolean occludes(Object state) {
        if (state == null || CAN_OCCLUDE == null) {
            return false;
        }
        try {
            return (boolean) CAN_OCCLUDE.invokeExact(state);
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
        if (BlockStates.has(state, BlockStates.SEE_THROUGH)) {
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
