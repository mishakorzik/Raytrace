package com.heonezen.raytrace.platform;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;

// One server level (dimension), with what the engine asks of it: identity, height and the loaded chunks. It takes the place of the
// plugin's Bukkit World, with the same method names, so the engine reads the same. Instances are immutable and safe on any thread.
public final class GameWorld {

    private static final MethodType OBJ_TO_OBJ = MethodType.methodType(Object.class, Object.class);
    private static final MethodType OBJ_TO_INT = MethodType.methodType(int.class, Object.class);

    // The server level, or null for a made-up world (self-checks and tests).
    private final Object level;
    // The dimension id, e.g. "minecraft:overworld".
    private final String id;
    private final UUID uid;
    private final int minY;
    private final int maxY;
    private final Object chunkMap;

    private GameWorld(Object level, String id, int minY, int maxY, Object chunkMap) {
        this.level = level;
        this.id = id;
        this.uid = UUID.nameUUIDFromBytes(("raytrace-world:" + id).getBytes(StandardCharsets.UTF_8));
        this.minY = minY;
        this.maxY = maxY;
        this.chunkMap = chunkMap;
    }

    // A made-up world with no server level behind it (self-checks and tests): every chunk is "not loaded".
    public static GameWorld virtual(String id, int minY, int maxY) {
        return new GameWorld(null, id, minY, maxY, null);
    }

    // ---- the level registry ----

    private static final Map<Object, GameWorld> WORLDS = Collections.synchronizedMap(new WeakHashMap<>());

    // The world of a server level (made once per level and kept while the level lives), or null for null.
    public static GameWorld of(Object level) {
        if (level == null) {
            return null;
        }
        GameWorld known = WORLDS.get(level);
        if (known != null) {
            return known;
        }
        GameWorld created = create(level);
        GameWorld previous;
        synchronized (WORLDS) {
            previous = WORLDS.putIfAbsent(level, created);
        }
        return previous != null ? previous : created;
    }

    // Whether this is a server level: the API refuses anything else instead of registering it as a world.
    public static boolean isServerLevel(Object level) {
        return level != null && Levels.SERVER_LEVEL != null && Levels.SERVER_LEVEL.isInstance(level);
    }

    // Forgets every level (the server stopped).
    public static void clear() {
        WORLDS.clear();
    }

    private static GameWorld create(Object level) {
        int minY = Levels.minY(level);
        int height = Levels.height(level);
        return new GameWorld(level, Levels.dimensionId(level), minY, minY + height, Levels.chunkMap(level));
    }

    // ---- what the engine asks ----

    public Object level() {
        return level;
    }

    // The dimension id, e.g. "minecraft:overworld"; also what config.yml lists worlds by.
    public String getName() {
        return id;
    }

    // A stable id derived from the dimension id.
    public UUID getUID() {
        return uid;
    }

    // The lowest block Y.
    public int getMinHeight() {
        return minY;
    }

    // One above the highest block Y.
    public int getMaxHeight() {
        return maxY;
    }

    // The names this world goes by in config.yml: its dimension id, and the folder name a Paper server gives the same world
    // ("world", "world_nether", "world_the_end"), so a configuration copied from the plugin keeps working.
    public String[] configNames() {
        return configNames(id);
    }

    static String[] configNames(String id) {
        String lower = id.toLowerCase(Locale.ROOT);
        return switch (lower) {
            case "minecraft:overworld" -> new String[]{id, "world", "overworld"};
            case "minecraft:the_nether" -> new String[]{id, "world_nether", "the_nether"};
            case "minecraft:the_end" -> new String[]{id, "world_the_end", "the_end"};
            default -> {
                int colon = id.indexOf(':');
                yield colon >= 0 && lower.startsWith("minecraft:") ? new String[]{id, id.substring(colon + 1)} : new String[]{id};
            }
        };
    }

    // The loaded, fully generated chunk at these chunk coordinates, or null. Never loads one. Safe on any thread: it reads the
    // chunk map's published snapshot of chunk holders (the map the server replaces as a whole, never edits in place).
    public Object chunkAt(int chunkX, int chunkZ) {
        Object map = chunkMap;
        if (map == null) {
            return null;
        }
        return Chunks.fullChunk(map, chunkX, chunkZ);
    }

    // The chunk at these coordinates, loaded or generated if need be. Main thread only.
    public Object loadChunk(int chunkX, int chunkZ) {
        return level == null ? null : Levels.loadChunk(level, chunkX, chunkZ);
    }

    // The block a new player would spawn at, as {x, y, z}, or the origin.
    public int[] spawn() {
        return level == null ? new int[3] : Levels.spawn(level);
    }

    // The level's dimension key (a ResourceKey), or null.
    public Object dimensionKey() {
        return level == null ? null : Levels.dimensionKey(level);
    }

    // The light engine of the level (for building chunk packets), or null.
    public Object lightEngine() {
        return level == null ? null : Levels.lightEngine(level);
    }

    @Override
    public String toString() {
        return id;
    }

    // Why the loaded chunks cannot be read on this version, or null.
    public static String chunkProblem() {
        return Chunks.problem();
    }

    // ---- level accessors ----

    private static final class Levels {
        static final Class<?> LEVEL = Handles.type("net.minecraft.world.level.Level");
        static final Class<?> SERVER_LEVEL = Handles.type("net.minecraft.server.level.ServerLevel");
        static final Class<?> CHUNK_CACHE = Handles.type("net.minecraft.server.level.ServerChunkCache");
        static final Class<?> RESOURCE_KEY = Handles.type("net.minecraft.resources.ResourceKey");
        static final MethodHandle MIN_Y = Handles.getter(LEVEL, OBJ_TO_INT, "getMinY", "getMinBuildHeight");
        static final MethodHandle HEIGHT = Handles.getter(LEVEL, OBJ_TO_INT, "getHeight");
        static final MethodHandle DIMENSION = Handles.getter(LEVEL, OBJ_TO_OBJ, "dimension");
        static final MethodHandle KEY_LOCATION = Handles.getter(RESOURCE_KEY, OBJ_TO_OBJ, "identifier", "location");
        static final MethodHandle CHUNK_SOURCE = Handles.getter(SERVER_LEVEL, OBJ_TO_OBJ, "getChunkSource");
        static final MethodHandle CHUNK_MAP = Handles.fieldGetter(CHUNK_CACHE, OBJ_TO_OBJ, "chunkMap");
        static final MethodHandle LOAD_CHUNK = Handles.virtual(LEVEL, MethodType.methodType(Object.class, Object.class, int.class, int.class), new Class<?>[]{int.class, int.class}, "getChunk");
        static final MethodHandle LIGHT_ENGINE = Handles.getter(LEVEL, OBJ_TO_OBJ, "getLightEngine");
        // On ServerLevel: getSharedSpawnPos is its own on 1.18 - 1.18.2 and Level's from 1.19 to 1.21.8; getRespawnData follows.
        static final MethodHandle SHARED_SPAWN = Handles.getter(SERVER_LEVEL, OBJ_TO_OBJ, "getSharedSpawnPos");
        static final MethodHandle RESPAWN_DATA = Handles.getter(SERVER_LEVEL, OBJ_TO_OBJ, "getRespawnData");

        static int minY(Object level) {
            try {
                return (int) MIN_Y.invokeExact(level);
            } catch (Throwable throwable) {
                return -64;
            }
        }

        static int height(Object level) {
            try {
                return (int) HEIGHT.invokeExact(level);
            } catch (Throwable throwable) {
                return 384;
            }
        }

        static Object dimensionKey(Object level) {
            try {
                return (Object) DIMENSION.invokeExact(level);
            } catch (Throwable throwable) {
                return null;
            }
        }

        static String dimensionId(Object level) {
            Object key = dimensionKey(level);
            if (key == null) {
                return "unknown:" + Integer.toHexString(System.identityHashCode(level));
            }
            try {
                Object location = (Object) KEY_LOCATION.invokeExact(key);
                if (location != null) {
                    return location.toString();
                }
            } catch (Throwable ignored) {
                // read it from the key's own text below
            }
            // "ResourceKey[minecraft:dimension / minecraft:overworld]"
            String text = key.toString();
            int slash = text.lastIndexOf(" / ");
            int end = text.lastIndexOf(']');
            return slash >= 0 && end > slash ? text.substring(slash + 3, end) : text;
        }

        static Object chunkMap(Object level) {
            try {
                Object source = (Object) CHUNK_SOURCE.invokeExact(level);
                return source == null ? null : (Object) CHUNK_MAP.invokeExact(source);
            } catch (Throwable throwable) {
                return null;
            }
        }

        static Object loadChunk(Object level, int chunkX, int chunkZ) {
            try {
                return (Object) LOAD_CHUNK.invokeExact(level, chunkX, chunkZ);
            } catch (Throwable throwable) {
                return null;
            }
        }

        static Object lightEngine(Object level) {
            try {
                return (Object) LIGHT_ENGINE.invokeExact(level);
            } catch (Throwable throwable) {
                return null;
            }
        }

        static int[] spawn(Object level) {
            Object pos = null;
            try {
                if (SHARED_SPAWN != null) {
                    pos = (Object) SHARED_SPAWN.invokeExact(level);
                } else if (RESPAWN_DATA != null) {
                    Object data = (Object) RESPAWN_DATA.invokeExact(level);
                    pos = data == null ? null : com.heonezen.raytrace.protocol.NativeProtocol.invokeIfPresent(data, "pos");
                }
            } catch (Throwable ignored) {
                // the origin below
            }
            if (pos == null) {
                return new int[3];
            }
            Number x = com.heonezen.raytrace.protocol.NativeProtocol.readNumber(pos, "getX", "x");
            Number y = com.heonezen.raytrace.protocol.NativeProtocol.readNumber(pos, "getY", "y");
            Number z = com.heonezen.raytrace.protocol.NativeProtocol.readNumber(pos, "getZ", "z");
            return x == null || y == null || z == null ? new int[3] : new int[]{x.intValue(), y.intValue(), z.intValue()};
        }
    }

    // ---- loaded chunks, from any thread ----

    private static final class Chunks {
        static final Class<?> CHUNK_MAP = Handles.type("net.minecraft.server.level.ChunkMap");
        static final Class<?> HOLDER = Handles.type("net.minecraft.server.level.ChunkHolder");
        static final Class<?> LEVEL_CHUNK = Handles.type("net.minecraft.world.level.chunk.LevelChunk");
        static final Class<?> CHUNK_RESULT = Handles.type("net.minecraft.server.level.ChunkResult");
        static final MethodHandle VISIBLE = Handles.fieldGetter(CHUNK_MAP, OBJ_TO_OBJ, "visibleChunkMap");
        static final MethodHandle FULL_FUTURE = Handles.fieldGetter(HOLDER, OBJ_TO_OBJ, "fullChunkFuture");
        // 1.20.5+: CompletableFuture<ChunkResult<LevelChunk>>.
        static final MethodHandle RESULT_OR_ELSE = Handles.virtual(CHUNK_RESULT, MethodType.methodType(Object.class, Object.class, Object.class), new Class<?>[]{Object.class}, "orElse");
        // Before 1.20.5: CompletableFuture<Either<LevelChunk, ChunkLoadingFailure>>.
        static final MethodHandle EITHER_LEFT = eitherLeft();

        private static MethodHandle eitherLeft() {
            try {
                Class<?> either = Class.forName("com.mojang.datafixers.util.Either", false, Chunks.class.getClassLoader());
                return java.lang.invoke.MethodHandles.publicLookup().findVirtual(either, "left", MethodType.methodType(Optional.class)).asType(OBJ_TO_OBJ);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError exception) {
                return null;
            }
        }

        static String problem() {
            if (CHUNK_MAP == null || HOLDER == null || LEVEL_CHUNK == null) {
                return "the ChunkMap / ChunkHolder / LevelChunk classes were not found";
            }
            if (VISIBLE == null || FULL_FUTURE == null) {
                return "ChunkMap.visibleChunkMap or ChunkHolder.fullChunkFuture was not found";
            }
            if (RESULT_OR_ELSE == null && EITHER_LEFT == null) {
                return "neither ChunkResult nor Either can be read";
            }
            return null;
        }

        static Object fullChunk(Object chunkMap, int chunkX, int chunkZ) {
            try {
                Object visible = (Object) VISIBLE.invokeExact(chunkMap);
                if (!(visible instanceof Long2ObjectMap<?> holders)) {
                    return null;
                }
                Object holder = holders.get((chunkX & 0xFFFFFFFFL) | ((chunkZ & 0xFFFFFFFFL) << 32));
                if (holder == null) {
                    return null;
                }
                Object future = (Object) FULL_FUTURE.invokeExact(holder);
                if (!(future instanceof CompletableFuture<?> pending)) {
                    return null;
                }
                Object result = pending.getNow(null);
                if (result == null) {
                    return null;
                }
                if (LEVEL_CHUNK.isInstance(result)) {
                    return result;
                }
                Object chunk;
                if (RESULT_OR_ELSE != null && CHUNK_RESULT.isInstance(result)) {
                    chunk = (Object) RESULT_OR_ELSE.invokeExact(result, (Object) null);
                } else if (EITHER_LEFT != null) {
                    Object left = (Object) EITHER_LEFT.invokeExact(result);
                    chunk = left instanceof Optional<?> optional ? optional.orElse(null) : null;
                } else {
                    return null;
                }
                return LEVEL_CHUNK.isInstance(chunk) ? chunk : null;
            } catch (Throwable throwable) {
                // A map being replaced or a holder in a state we cannot read: treated as not loaded.
                return null;
            }
        }
    }
}
