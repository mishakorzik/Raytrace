package com.heonezen.raytrace.platform;

import com.heonezen.raytrace.util.Mappings;

import java.lang.reflect.Constructor;
import java.util.BitSet;

// Builds the game's own chunk and light packets for a loaded chunk, the way the server sends them: chunks are resent after the
// masking settings changed, light once terrain turns real. Main thread only (the packets read the chunk and its light).
public final class ChunkPackets {

    private static final Constructor<?> CONSTRUCTOR = constructor();
    // Before 1.20 the constructor takes a trailing "trust edges" flag.
    private static final boolean TRUST_EDGES = CONSTRUCTOR != null && CONSTRUCTOR.getParameterCount() == 5;
    private static final Constructor<?> CHUNK_POS = chunkPos();
    private static final Constructor<?> LIGHT = lightConstructor();
    // The same flag, on the light update before 1.20.
    private static final boolean LIGHT_TRUST_EDGES = LIGHT != null && LIGHT.getParameterCount() == 5;

    private ChunkPackets() {}

    private static Constructor<?> chunkPos() {
        try {
            return Mappings.forName("net.minecraft.world.level.ChunkPos").getConstructor(int.class, int.class);
        } catch (Throwable throwable) {
            return null;
        }
    }

    private static Constructor<?> lightConstructor() {
        try {
            Class<?> packet = Mappings.forName("net.minecraft.network.protocol.game.ClientboundLightUpdatePacket");
            Class<?> position = Mappings.forName("net.minecraft.world.level.ChunkPos");
            Class<?> light = Mappings.forName("net.minecraft.world.level.lighting.LevelLightEngine");
            try {
                return packet.getConstructor(position, light, BitSet.class, BitSet.class);
            } catch (NoSuchMethodException older) {
                return packet.getConstructor(position, light, BitSet.class, BitSet.class, boolean.class);
            }
        } catch (Throwable throwable) {
            return null;
        }
    }

    // Why light updates cannot be built, or null.
    public static String lightProblem() {
        if (CHUNK_POS == null) {
            return "the ChunkPos(int, int) constructor was not found";
        }
        return LIGHT == null ? "the ClientboundLightUpdatePacket(ChunkPos, LevelLightEngine, BitSet, BitSet) constructor was not found" : null;
    }

    // The game's light update for some light sections of a chunk (bit i is light section i, the lowest one lying below the world),
    // both layers, as the server has them now; null when it cannot be built.
    public static Object buildLight(GameWorld world, int chunkX, int chunkZ, BitSet sections) {
        if (LIGHT == null || CHUNK_POS == null || world == null) {
            return null;
        }
        Object light = world.lightEngine();
        if (light == null) {
            return null;
        }
        try {
            Object position = CHUNK_POS.newInstance(chunkX, chunkZ);
            return LIGHT_TRUST_EDGES ? LIGHT.newInstance(position, light, sections, sections, Boolean.TRUE) : LIGHT.newInstance(position, light, sections, sections);
        } catch (Throwable throwable) {
            return null;
        }
    }

    private static Constructor<?> constructor() {
        try {
            Class<?> packet = Mappings.forName("net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket");
            Class<?> chunk = Mappings.forName("net.minecraft.world.level.chunk.LevelChunk");
            Class<?> light = Mappings.forName("net.minecraft.world.level.lighting.LevelLightEngine");
            try {
                return packet.getConstructor(chunk, light, BitSet.class, BitSet.class);
            } catch (NoSuchMethodException older) {
                return packet.getConstructor(chunk, light, BitSet.class, BitSet.class, boolean.class);
            }
        } catch (Throwable throwable) {
            return null;
        }
    }

    // Why chunk packets cannot be built, or null.
    public static String problem() {
        return CONSTRUCTOR == null ? "the ClientboundLevelChunkWithLightPacket(LevelChunk, LevelLightEngine, BitSet, BitSet) constructor was not found" : null;
    }

    // A chunk packet for the loaded chunk at these coordinates, or null when it is not loaded (never loads one).
    public static Object build(GameWorld world, int chunkX, int chunkZ) {
        if (CONSTRUCTOR == null || world == null) {
            return null;
        }
        Object chunk = world.chunkAt(chunkX, chunkZ);
        Object light = chunk == null ? null : world.lightEngine();
        if (chunk == null || light == null) {
            return null;
        }
        try {
            return TRUST_EDGES ? CONSTRUCTOR.newInstance(chunk, light, null, null, Boolean.TRUE) : CONSTRUCTOR.newInstance(chunk, light, null, null);
        } catch (Throwable throwable) {
            return null;
        }
    }
}
