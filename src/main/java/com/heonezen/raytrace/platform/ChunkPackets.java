package com.heonezen.raytrace.platform;

import com.heonezen.raytrace.util.Mappings;

import java.lang.reflect.Constructor;
import java.util.BitSet;

// Builds the game's own chunk packet for a loaded chunk, the way the server sends chunks: used to resend chunks after the masking
// settings changed. Main thread only (the packet reads the chunk and its light).
public final class ChunkPackets {

    private static final Constructor<?> CONSTRUCTOR = constructor();
    // Before 1.20 the constructor takes a trailing "trust edges" flag.
    private static final boolean TRUST_EDGES = CONSTRUCTOR != null && CONSTRUCTOR.getParameterCount() == 5;

    private ChunkPackets() {}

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
