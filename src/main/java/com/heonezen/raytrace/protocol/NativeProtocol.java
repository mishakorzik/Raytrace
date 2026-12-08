package com.heonezen.raytrace.protocol;

import com.heonezen.raytrace.util.Mappings;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

// Netty packet layer. Server internals are reached reflectively and every lookup is cached.
public final class NativeProtocol {

    private NativeProtocol() {}

    // A failed lookup. It carries no stack trace: these are expected and caught constantly.
    private static final class MissingMember extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        MissingMember(String message) {
            super(message);
        }

        @Override
        public synchronized Throwable fillInStackTrace() {
            return this;
        }
    }

    // Wraps a reflective failure without capturing a stack trace for the common case.
    private static IllegalStateException failure(Throwable cause) {
        return new IllegalStateException(cause);
    }

    private static final Field NO_FIELD;

    static {
        try {
            NO_FIELD = NativeProtocol.class.getDeclaredField("NO_FIELD");
        } catch (NoSuchFieldException exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }

    private static final Method NO_METHOD;

    static {
        try {
            NO_METHOD = NativeProtocol.class.getDeclaredMethod("failure", Throwable.class);
        } catch (NoSuchMethodException exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }

    // Resolved members per class and name (NO_FIELD / NO_METHOD when missing); a lookup allocates nothing.
    private static final ClassValue<ConcurrentHashMap<String, Field>> FIELDS = new ClassValue<>() {
        @Override
        protected ConcurrentHashMap<String, Field> computeValue(Class<?> type) {
            return new ConcurrentHashMap<>();
        }
    };
    private static final ClassValue<ConcurrentHashMap<String, Method>> METHODS = new ClassValue<>() {
        @Override
        protected ConcurrentHashMap<String, Method> computeValue(Class<?> type) {
            return new ConcurrentHashMap<>();
        }
    };

    private static Field lookupField(Class<?> owner, String name) {
        ConcurrentHashMap<String, Field> fields = FIELDS.get(owner);
        Field cached = fields.get(name);
        if (cached == null) {
            cached = resolveField(owner, name);
            fields.put(name, cached);
        }
        return cached;
    }

    private static Field field(Class<?> owner, String name) {
        Field cached = lookupField(owner, name);
        if (cached == NO_FIELD) {
            throw new MissingMember("No field '" + name + "' on " + owner.getName());
        }
        return cached;
    }

    private static Field resolveField(Class<?> owner, String name) {
        Class<?> current = owner;
        while (current != null) {
            try {
                Field found = Mappings.declaredField(current, name);
                found.setAccessible(true);
                return found;
            } catch (NoSuchFieldException ignored) {
                current = current.getSuperclass();
            } catch (RuntimeException exception) {
                return NO_FIELD;
            }
        }
        return NO_FIELD;
    }

    public static Object get(Object target, String name) {
        Field field = field(target.getClass(), name);
        try {
            return field.get(target);
        } catch (IllegalAccessException exception) {
            throw failure(exception);
        }
    }

    public static int getInt(Object target, String name) {
        Field field = field(target.getClass(), name);
        try {
            return field.getType() == int.class ? field.getInt(target) : ((Number) field.get(target)).intValue();
        } catch (IllegalAccessException exception) {
            throw failure(exception);
        }
    }

    public static void set(Object target, String name, Object value) {
        Field field = field(target.getClass(), name);
        try {
            field.set(target, value);
        } catch (IllegalAccessException exception) {
            throw failure(exception);
        }
    }

    // The runtime name of a field of this class (or a superclass) given by its Mojang name, or null when it has none.
    static String runtimeFieldName(Class<?> owner, String name) {
        Field found = lookupField(owner, name);
        return found == NO_FIELD ? null : found.getName();
    }

    public static Object staticField(String className, String name) {
        try {
            Field found = Mappings.anyField(Mappings.forName(className), name);
            return found.get(null);
        } catch (ReflectiveOperationException exception) {
            throw failure(exception);
        }
    }

    private static Method lookupZeroArgMethod(Class<?> owner, String name) {
        ConcurrentHashMap<String, Method> methods = METHODS.get(owner);
        Method cached = methods.get(name);
        if (cached == null) {
            try {
                cached = Mappings.method(owner, name);
                cached.setAccessible(true);
            } catch (ReflectiveOperationException | RuntimeException exception) {
                cached = NO_METHOD;
            }
            methods.put(name, cached);
        }
        return cached;
    }

    private static Method zeroArgMethod(Class<?> owner, String name) {
        Method cached = lookupZeroArgMethod(owner, name);
        if (cached == NO_METHOD) {
            throw new MissingMember("No method '" + name + "()' on " + owner.getName());
        }
        return cached;
    }

    // Shared empty argument list: a bare invoke(target) would allocate a new empty array per call.
    private static final Object[] NO_ARGS = new Object[0];

    // Invokes a no-argument method by name.
    public static Object invoke(Object target, String name) {
        try {
            return zeroArgMethod(target.getClass(), name).invoke(target, NO_ARGS);
        } catch (ReflectiveOperationException exception) {
            throw failure(exception);
        }
    }

    // Invokes a static method by name.
    public static Object invokeStatic(Class<?> owner, String name, Class<?>[] types, Object[] args) {
        try {
            Method method = Mappings.method(owner, name, types);
            method.setAccessible(true);
            return method.invoke(null, args);
        } catch (ReflectiveOperationException exception) {
            throw failure(exception);
        }
    }

    // Invokes a no-argument method if the class has it, otherwise null; never throws for a missing method.
    public static Object invokeIfPresent(Object target, String name) {
        if (target == null) {
            return null;
        }
        Method method = lookupZeroArgMethod(target.getClass(), name);
        if (method == NO_METHOD) {
            return null;
        }
        try {
            return method.invoke(target, NO_ARGS);
        } catch (ReflectiveOperationException | RuntimeException exception) {
            return null;
        }
    }

    // The dimension key a login or respawn packet sends the client into, or null:
    // commonPlayerSpawnInfo().dimension() since 1.20.2, dimension() / getDimension() on the packet before.
    public static Object spawnDimension(Object packet) {
        Object info = invokeIfPresent(packet, "commonPlayerSpawnInfo");
        Object source = info != null ? info : packet;
        Object key = invokeIfPresent(source, "dimension");
        return key != null ? key : invokeIfPresent(source, "getDimension");
    }

    // Whether a class has a no-argument method or a field of this name (cached like every lookup).
    public static boolean hasMember(Class<?> type, String name) {
        return lookupZeroArgMethod(type, name) != NO_METHOD || lookupField(type, name) != NO_FIELD;
    }

    // Whether readEntityId finds an int id field in this class.
    public static boolean hasIntField(Class<?> type, String... names) {
        for (String name : names) {
            Field found = lookupField(type, name);
            if (found != NO_FIELD && found.getType() == int.class) {
                return true;
            }
        }
        return false;
    }

    // Reads the first of several numeric accessors a class has, without throwing.
    public static Number readNumber(Object target, String... names) {
        Class<?> type = target.getClass();
        for (String name : names) {
            Method method = lookupZeroArgMethod(type, name);
            if (method != NO_METHOD) {
                try {
                    Object value = method.invoke(target, NO_ARGS);
                    if (value instanceof Number number) {
                        return number;
                    }
                } catch (ReflectiveOperationException | RuntimeException ignored) {
                    // unreadable: try a field
                }
            }
            Field field = lookupField(type, name);
            if (field != NO_FIELD) {
                try {
                    Object value = field.get(target);
                    if (value instanceof Number number) {
                        return number;
                    }
                } catch (IllegalAccessException | RuntimeException ignored) {
                    // next name
                }
            }
        }
        return null;
    }

    // The first non-null field of several candidate names, or null.
    public static Object readFirstField(Object target, String... names) {
        Class<?> type = target.getClass();
        for (String name : names) {
            Field field = lookupField(type, name);
            if (field == NO_FIELD) {
                continue;
            }
            try {
                Object value = field.get(target);
                if (value != null) {
                    return value;
                }
            } catch (IllegalAccessException | RuntimeException ignored) {
                // try the next name
            }
        }
        return null;
    }

    private static final Object NO_INT_FIELD = new Object();
    private static final ConcurrentHashMap<Class<?>, Object> INT_ID_FIELDS = new ConcurrentHashMap<>();

    // Returned by readEntityId when a packet has no entity id.
    public static final int NO_ENTITY_ID = Integer.MIN_VALUE;

    // The entity id of a packet, or NO_ENTITY_ID; unboxed, since it runs for every entity packet.
    public static int readEntityId(Object packet, String... names) {
        Class<?> type = packet.getClass();
        Object cached = INT_ID_FIELDS.get(type);
        if (cached == null) {
            cached = NO_INT_FIELD;
            for (String name : names) {
                Field found = resolveField(type, name);
                if (found != NO_FIELD && found.getType() == int.class) {
                    cached = found;
                    break;
                }
            }
            INT_ID_FIELDS.put(type, cached);
        }
        if (cached == NO_INT_FIELD) {
            return NO_ENTITY_ID;
        }
        try {
            return ((Field) cached).getInt(packet);
        } catch (IllegalAccessException | RuntimeException exception) {
            return NO_ENTITY_ID;
        }
    }

    // The Netty channel behind a player's network listener.
    public static Channel channelOf(Object listener) {
        return com.heonezen.raytrace.platform.Game.channel(connectionOf(listener));
    }

    // The server's network connection object behind a player's network listener (the thing packets are sent through).
    public static Object connectionOf(Object listener) {
        return com.heonezen.raytrace.platform.Game.connection(listener);
    }

    // Adds the handler at the end of the pipeline, before the server's encoder.
    public static void install(Channel channel, ChannelDuplexHandler handler) {
        if (channel == null) {
            return;
        }
        // Replacing an old handler makes a plugin reload safe: the new engine must not leave the previous engine's interceptor in the pipeline.
        if (channel.pipeline().get("raytrace") != null) {
            channel.pipeline().remove("raytrace");
        }
        channel.pipeline().addLast("raytrace", handler);
    }

    // Removes this plugin's handler from a channel, if present.
    public static void uninstall(Channel channel) {
        if (channel == null) {
            return;
        }
        try {
            if (channel.pipeline().get("raytrace") != null) {
                channel.pipeline().remove("raytrace");
            }
        } catch (RuntimeException ignored) {
            // The channel is already closing; there is nothing left to remove.
        }
    }

    private record SendBinding(Class<?> type, MethodHandle handle) {}

    private static volatile SendBinding sendBinding;

    // Sends a packet through the server's own connection, so the server does the encoding.
    public static void send(Object connection, Object packet) {
        try {
            Class<?> type = connection.getClass();
            SendBinding binding = sendBinding;
            if (binding == null || binding.type() != type) {
                Method method = Mappings.method(type, "send", Mappings.forName("net.minecraft.network.protocol.Packet"));
                MethodHandle handle = MethodHandles.publicLookup().unreflect(method).asType(MethodType.methodType(void.class, Object.class, Object.class));
                binding = new SendBinding(type, handle);
                sendBinding = binding;
            }
            binding.handle().invokeExact(connection, packet);
        } catch (Throwable throwable) {
            throw failure(throwable);
        }
    }

    private static volatile Constructor<?> removeEntitiesConstructor;

    // Builds a remove-entities packet for these ids.
    public static Object newRemoveEntities(int... ids) {
        try {
            Constructor<?> constructor = removeEntitiesConstructor;
            if (constructor == null) {
                Class<?> packetClass = Mappings.forName("net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket");
                constructor = packetClass.getConstructor(int[].class);
                removeEntitiesConstructor = constructor;
            }
            return constructor.newInstance((Object) ids);
        } catch (ReflectiveOperationException | RuntimeException exception) {
            return null;
        }
    }

    private static volatile Constructor<?> bundleConstructor;

    private static final String[] BUNDLE_FIELDS = {"packets"};

    // The packets inside a bundle (read-only, may be the bundle's own list), or null if this server does not expose them.
    @SuppressWarnings("unchecked")
    public static List<Object> bundleSubPackets(Object bundle) {
        try {
            Object value;
            try {
                value = invoke(bundle, "subPackets");
            } catch (RuntimeException missing) {
                value = readFirstField(bundle, BUNDLE_FIELDS);
            }
            if (value instanceof List<?> list) {
                // Callers only read it, so the bundle's own list is used without a copy.
                return (List<Object>) list;
            }
            if (!(value instanceof Iterable<?> iterable)) {
                return null;
            }
            List<Object> result = new ArrayList<>();
            for (Object packet : iterable) {
                result.add(packet);
            }
            return result;
        } catch (RuntimeException exception) {
            return null;
        }
    }

    // A new bundle of the same class holding these packets, or null if it cannot be built.
    public static Object newBundle(Object template, List<Object> packets) {
        try {
            Constructor<?> constructor = bundleConstructor;
            if (constructor == null || constructor.getDeclaringClass() != template.getClass()) {
                constructor = template.getClass().getConstructor(Iterable.class);
                bundleConstructor = constructor;
            }
            return constructor.newInstance(packets);
        } catch (ReflectiveOperationException | RuntimeException exception) {
            return null;
        }
    }

    // The client handles at most this many packets in one bundle.
    public static final int MAX_BUNDLE_PACKETS = 4096;

    private static final Constructor<?> GAME_BUNDLE = gameBundleConstructor();

    // The game bundle (1.19.4+) constructor, looked up once; null on servers without bundles.
    private static Constructor<?> gameBundleConstructor() {
        try {
            return Mappings.forName("net.minecraft.network.protocol.game.ClientboundBundlePacket").getConstructor(Iterable.class);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError exception) {
            return null;
        }
    }

    // Whether this server can send packets as one bundle, which the client applies within a single tick.
    public static boolean bundlesSupported() {
        return GAME_BUNDLE != null;
    }

    // A new game bundle holding these packets, or null if it cannot be built.
    public static Object newGameBundle(List<Object> packets) {
        if (GAME_BUNDLE == null || packets.size() > MAX_BUNDLE_PACKETS) {
            return null;
        }
        try {
            return GAME_BUNDLE.newInstance(packets);
        } catch (ReflectiveOperationException | RuntimeException exception) {
            return null;
        }
    }

    // Locator-bar waypoint packets (1.21.6+).
    private static final class Waypoints {
        static final Waypoints INSTANCE = create();

        final Constructor<?> packetConstructor;
        final Method setAzimuth;
        final Method removeWaypoint;
        final Class<?> operationClass;

        private Waypoints(Constructor<?> packetConstructor, Method setAzimuth, Method removeWaypoint, Class<?> operationClass) {
            this.packetConstructor = packetConstructor;
            this.setAzimuth = setAzimuth;
            this.removeWaypoint = removeWaypoint;
            this.operationClass = operationClass;
        }

        // The operation constant of this name (TRACK, UPDATE, UNTRACK). Enum names are the game's own on every version.
        Object operation(String name) {
            for (Object constant : operationClass.getEnumConstants()) {
                if (((Enum<?>) constant).name().equals(name)) {
                    return constant;
                }
            }
            throw new IllegalArgumentException("no waypoint operation " + name);
        }

        private static Waypoints create() {
            try {
                Class<?> packet = Mappings.forName("net.minecraft.network.protocol.game.ClientboundTrackedWaypointPacket");
                Class<?> operation = Mappings.forName("net.minecraft.network.protocol.game.ClientboundTrackedWaypointPacket$Operation");
                Class<?> waypoint = Mappings.forName("net.minecraft.world.waypoints.TrackedWaypoint");
                Class<?> icon = Mappings.forName("net.minecraft.world.waypoints.Waypoint$Icon");
                Constructor<?> constructor = packet.getConstructor(operation, waypoint);
                Method azimuth = Mappings.method(waypoint, "setAzimuth", java.util.UUID.class, icon, float.class);
                Method remove = Mappings.method(packet, "removeWaypoint", java.util.UUID.class);
                if (!operation.isEnum()) {
                    return null;
                }
                return new Waypoints(constructor, azimuth, remove, operation);
            } catch (Throwable throwable) {
                return null;
            }
        }
    }

    // A waypoint packet ("TRACK" or "UPDATE") carrying only a direction for this UUID, or null.
    public static Object newAzimuthWaypoint(String operation, java.util.UUID uuid, Object icon, float azimuth) {
        Waypoints waypoints = Waypoints.INSTANCE;
        if (waypoints == null) {
            return null;
        }
        try {
            Object waypoint = waypoints.setAzimuth.invoke(null, uuid, icon, azimuth);
            return waypoints.packetConstructor.newInstance(waypoints.operation(operation), waypoint);
        } catch (Throwable throwable) {
            return null;
        }
    }

    // A waypoint packet with this operation for an existing waypoint object, or null.
    public static Object newWaypointPacket(String operation, Object waypoint) {
        Waypoints waypoints = Waypoints.INSTANCE;
        if (waypoints == null) {
            return null;
        }
        try {
            return waypoints.packetConstructor.newInstance(waypoints.operation(operation), waypoint);
        } catch (Throwable throwable) {
            return null;
        }
    }

    // A packet that takes this waypoint off the client's locator bar, or null.
    public static Object newWaypointRemove(java.util.UUID uuid) {
        Waypoints waypoints = Waypoints.INSTANCE;
        if (waypoints == null) {
            return null;
        }
        try {
            return waypoints.removeWaypoint.invoke(null, uuid);
        } catch (Throwable throwable) {
            return null;
        }
    }

    // @return a problem rewriting bundles, or null
    public static String bundleSupportProblem() {
        try {
            Class<?> bundle = Mappings.forName("net.minecraft.network.protocol.game.ClientboundBundlePacket");
            bundle.getConstructor(Iterable.class);
            if (!Iterable.class.isAssignableFrom(Mappings.method(bundle, "subPackets").getReturnType())) {
                return "the bundle packet no longer exposes its packets as an Iterable";
            }
            return null;
        } catch (ClassNotFoundException exception) {
            // No bundle packet at all means nothing is ever bundled.
            return null;
        } catch (Throwable throwable) {
            return "the bundle packet could not be inspected (" + throwable + ")";
        }
    }

    // Block-change packets are shared by all tracking players, so masking builds a private copy.
    private static volatile Constructor<?> blockUpdateConstructor;

    // Builds a private single-block-update packet for one player.
    public static Object copyBlockUpdate(Object packet, Object blockState) {
        try {
            Constructor<?> constructor = blockUpdateConstructor(packet.getClass());
            return constructor.newInstance(get(packet, "pos"), blockState);
        } catch (Throwable throwable) {
            return null;
        }
    }

    private static volatile Constructor<?> blockPosConstructor;

    // A single-block-update packet for one block, or null.
    public static Object newBlockUpdate(int x, int y, int z, Object blockState) {
        try {
            Constructor<?> position = blockPosConstructor;
            if (position == null) {
                position = Mappings.forName("net.minecraft.core.BlockPos").getConstructor(int.class, int.class, int.class);
                blockPosConstructor = position;
            }
            Class<?> packetClass = Mappings.forName("net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket");
            return blockUpdateConstructor(packetClass).newInstance(position.newInstance(x, y, z), blockState);
        } catch (Throwable throwable) {
            return null;
        }
    }

    private static Constructor<?> blockUpdateConstructor(Class<?> packetClass) throws ReflectiveOperationException {
        Constructor<?> cached = blockUpdateConstructor;
        if (cached != null && cached.getDeclaringClass() == packetClass) {
            return cached;
        }
        synchronized (NativeProtocol.class) {
            cached = blockUpdateConstructor;
            if (cached != null && cached.getDeclaringClass() == packetClass) {
                return cached;
            }
            Class<?> blockPos = Mappings.forName("net.minecraft.core.BlockPos");
            Class<?> blockState = Mappings.forName("net.minecraft.world.level.block.state.BlockState");
            Constructor<?> constructor = packetClass.getConstructor(blockPos, blockState);
            blockUpdateConstructor = constructor;
            return constructor;
        }
    }

    // The section block-update packet as the game keeps it: its section, the packed positions and the block states. The game's own
    // constructors read the states out of a live chunk section, so a packet with states of our choosing is built field by field.
    private static final class SectionUpdates {
        static final Class<?> PACKET = optionalGameClass("net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket");
        static final Class<?> STATE = optionalGameClass("net.minecraft.world.level.block.state.BlockState");
        static final Method SECTION_POS_OF = sectionPosFactory();

        private static Method sectionPosFactory() {
            try {
                return Mappings.anyMethod(Mappings.forName("net.minecraft.core.SectionPos"), "of", int.class, int.class, int.class);
            } catch (Throwable throwable) {
                return null;
            }
        }

        // Why such packets cannot be built here, or null.
        static String problem() {
            if (PACKET == null || STATE == null) {
                return "the section block-update packet or the block state class was not found";
            }
            if (SECTION_POS_OF == null) {
                return "SectionPos.of(int, int, int) was not found";
            }
            if (runtimeFieldName(PACKET, "sectionPos") == null || runtimeFieldName(PACKET, "positions") == null || runtimeFieldName(PACKET, "states") == null) {
                return "the section block-update packet has no sectionPos / positions / states field";
            }
            if (!PACKET.isRecord() && COPIERS.get(PACKET) == NO_COPIER) {
                return "the section block-update packet cannot be created without its constructors";
            }
            return null;
        }

        // A packet holding exactly these entries; the arrays are the packet's own from here on.
        static Object build(Object sectionPos, short[] positions, Object[] states, Object suppressLight) {
            if (PACKET == null) {
                return null;
            }
            boolean hasLightFlag = runtimeFieldName(PACKET, "suppressLightUpdates") != null;
            if (hasLightFlag) {
                return copyWith(PACKET, null, new String[]{"sectionPos", "positions", "states", "suppressLightUpdates"}, new Object[]{sectionPos, positions, states, suppressLight == null ? Boolean.FALSE : suppressLight});
            }
            return copyWith(PACKET, null, new String[]{"sectionPos", "positions", "states"}, new Object[]{sectionPos, positions, states});
        }

        // A block-state array of the game's own type, which the packet's field requires.
        static Object[] stateArray(int length) {
            return (Object[]) java.lang.reflect.Array.newInstance(STATE, length);
        }
    }

    private static Class<?> optionalGameClass(String mojangName) {
        return Mappings.optionalClass(mojangName);
    }

    // Builds a private section-update packet; the shared original is never modified.
    public static Object copySectionBlocksUpdate(Object packet, short[] positions, Object[] states, Object[] replacements) {
        try {
            if (SectionUpdates.STATE == null) {
                return null;
            }
            int count = Math.min(positions.length, states.length);
            Object[] values = SectionUpdates.stateArray(count);
            System.arraycopy(states, 0, values, 0, count);
            for (int i = 0; i < replacements.length && i < count; i++) {
                if (replacements[i] != null) {
                    values[i] = replacements[i];
                }
            }
            short[] ownPositions = positions.length == count ? positions.clone() : java.util.Arrays.copyOf(positions, count);
            Object suppress = runtimeFieldName(packet.getClass(), "suppressLightUpdates") != null ? get(packet, "suppressLightUpdates") : null;
            return SectionUpdates.build(get(packet, "sectionPos"), ownPositions, values, suppress);
        } catch (Throwable throwable) {
            return null;
        }
    }

    // Builds a section block-update packet from scratch, straight from server block states.
    public static Object newSectionBlocksUpdate(int sectionX, int sectionY, int sectionZ, short[] positions, Object[] states, int count) {
        try {
            if (SectionUpdates.SECTION_POS_OF == null || SectionUpdates.STATE == null) {
                return null;
            }
            short[] usedPositions = java.util.Arrays.copyOf(positions, count);
            Object[] usedStates = SectionUpdates.stateArray(count);
            System.arraycopy(states, 0, usedStates, 0, count);
            Object section = SectionUpdates.SECTION_POS_OF.invoke(null, sectionX, sectionY, sectionZ);
            return SectionUpdates.build(section, usedPositions, usedStates, Boolean.FALSE);
        } catch (Throwable throwable) {
            return null;
        }
    }

    // Per-player outgoing handler; all decisions are made by the Interceptor.
    public static final class OutboundHandler extends ChannelDuplexHandler {

        private final Interceptor interceptor;
        private final Object owner;

        public OutboundHandler(Interceptor interceptor, Object owner) {
            this.interceptor = interceptor;
            this.owner = owner;
        }

        @Override
        public void write(ChannelHandlerContext context, Object message, ChannelPromise promise) throws Exception {
            if (message != null) {
                Object forwarded = interceptor.intercept(owner, message);
                if (forwarded == null) {
                    // The interceptor consumed the packet.
                    promise.trySuccess();
                    return;
                }
                if (forwarded != message) {
                    // Replace the shared broadcast packet with this player's copy.
                    context.write(forwarded, promise);
                    return;
                }
            }
            super.write(context, message, promise);
        }
    }

    // Decides what happens to one outgoing packet.
    public interface Interceptor {
        Object intercept(Object owner, Object packet);
    }

    // Lazily resolved server chunk classes; the plugin never encodes a section itself.
    private static final class ChunkFormat {

        private static volatile ChunkFormat instance;

        final Method sectionRead;
        final Method sectionWrite;
        final Method sectionRecalc;
        final Method getStates;
        final Method get;
        final Method getAndSet;
        // Direct handles for the two calls the per-block loops make thousands of times.
        final MethodHandle getHandle;
        final MethodHandle getAndSetHandle;
        // All four or none.
        final MethodHandle readHandle;
        final MethodHandle writeHandle;
        final MethodHandle recalcHandle;
        final MethodHandle statesHandle;

        void read(Object section, Object buffer) throws Throwable {
            if (readHandle != null) {
                readHandle.invokeExact(section, buffer);
            } else {
                sectionRead.invoke(section, buffer);
            }
        }

        void write(Object section, Object buffer) throws Throwable {
            if (writeHandle != null) {
                writeHandle.invokeExact(section, buffer);
            } else {
                sectionWrite.invoke(section, buffer);
            }
        }

        void recalc(Object section) throws Throwable {
            if (recalcHandle != null) {
                recalcHandle.invokeExact(section);
            } else {
                sectionRecalc.invoke(section);
            }
        }

        Object states(Object section) throws Throwable {
            return statesHandle != null ? (Object) statesHandle.invokeExact(section) : getStates.invoke(section);
        }
        final java.lang.reflect.Constructor<?> sectionConstructor;
        final java.lang.reflect.Constructor<?> bufferConstructor;
        final java.lang.reflect.Constructor<?> singleValueContainer;
        final java.lang.reflect.Constructor<?> legacySingleValueContainer;
        final Object legacyBlockRegistry;
        final Object legacyBiomeRegistry;
        final Field strategyField;
        final boolean requiresFactory;

        private ChunkFormat() throws ReflectiveOperationException {
            Class<?> containerClass = Mappings.forName("net.minecraft.world.level.chunk.PalettedContainer");
            Class<?> sectionClass = Mappings.forName("net.minecraft.world.level.chunk.LevelChunkSection");
            Class<?> bufferClass = Mappings.forName("net.minecraft.network.FriendlyByteBuf");
            Class<?> strategyClass = strategyClass();
            sectionRead = Mappings.method(sectionClass, "read", bufferClass);
            sectionWrite = Mappings.method(sectionClass, "write", bufferClass);
            sectionRecalc = Mappings.method(sectionClass, "recalcBlockCounts");
            getStates = Mappings.method(sectionClass, "getStates");
            get = Mappings.method(containerClass, "get", int.class, int.class, int.class);
            getAndSet = Mappings.method(containerClass, "getAndSet", int.class, int.class, int.class, Object.class);
            MethodHandle directGet = null;
            MethodHandle directGetAndSet = null;
            try {
                directGet = MethodHandles.publicLookup().unreflect(get).asType(MethodType.methodType(Object.class, Object.class, int.class, int.class, int.class));
                directGetAndSet = MethodHandles.publicLookup().unreflect(getAndSet).asType(MethodType.methodType(Object.class, Object.class, int.class, int.class, int.class, Object.class));
            } catch (IllegalAccessException | RuntimeException ignored) {
                // The reflective Method is used instead.
            }
            getHandle = directGet;
            getAndSetHandle = directGetAndSet;
            // The per-section calls, as handles too: Method.invoke builds an argument array on every call.
            MethodHandle read = null;
            MethodHandle write = null;
            MethodHandle recalc = null;
            MethodHandle states = null;
            try {
                MethodHandles.Lookup lookup = MethodHandles.publicLookup();
                read = lookup.unreflect(sectionRead).asType(MethodType.methodType(void.class, Object.class, Object.class));
                write = lookup.unreflect(sectionWrite).asType(MethodType.methodType(void.class, Object.class, Object.class));
                recalc = lookup.unreflect(sectionRecalc).asType(MethodType.methodType(void.class, Object.class));
                states = lookup.unreflect(getStates).asType(MethodType.methodType(Object.class, Object.class));
            } catch (IllegalAccessException | RuntimeException ignored) {
                read = null;
            }
            boolean handles = read != null && write != null && recalc != null && states != null;
            readHandle = handles ? read : null;
            writeHandle = handles ? write : null;
            recalcHandle = handles ? recalc : null;
            statesHandle = handles ? states : null;
            bufferConstructor = bufferClass.getConstructor(ByteBuf.class);
            strategyField = Mappings.declaredField(containerClass, "strategy");
            strategyField.setAccessible(true);

            // 1.21.5+ builds sections from a PalettedContainerFactory; 1.21.4 and older use the biome registry directly, with no factory class.
            java.lang.reflect.Constructor<?> modernSection = null;
            java.lang.reflect.Constructor<?> modernSingle = null;
            java.lang.reflect.Constructor<?> oldSection = null;
            java.lang.reflect.Constructor<?> oldSingle = null;
            Object blockRegistry = null;
            Object biomeRegistry = null;
            try {
                Class<?> factoryClass = Mappings.forName("net.minecraft.world.level.chunk.PalettedContainerFactory");
                modernSection = sectionClass.getConstructor(factoryClass);
                modernSingle = containerClass.getConstructor(Object.class, strategyClass);
            } catch (Throwable modernFailure) {
                // Resolved by parameter type, not class name: the remapper can rename internals (it did on 1.21.4).
                blockRegistry = blockStateRegistry();
                biomeRegistry = biomeRegistry();
                for (java.lang.reflect.Constructor<?> candidate : sectionClass.getConstructors()) {
                    Class<?>[] parameters = candidate.getParameterTypes();
                    // (registry) on 1.20 - 1.21.4; (int sectionY, registry) before 1.20.
                    if ((parameters.length == 1 && parameters[0].isInstance(biomeRegistry)) || (parameters.length == 2 && parameters[0] == int.class && parameters[1].isInstance(biomeRegistry))) {
                        oldSection = candidate;
                        break;
                    }
                }
                for (java.lang.reflect.Constructor<?> candidate : containerClass.getConstructors()) {
                    Class<?>[] parameters = candidate.getParameterTypes();
                    if (parameters.length == 3 && parameters[0].isInstance(blockRegistry) && parameters[1] == Object.class && parameters[2] == strategyClass) {
                        oldSingle = candidate;
                        break;
                    }
                }
                if (oldSection == null || oldSingle == null) {
                    throw new NoSuchMethodException("the legacy LevelChunkSection / PalettedContainer constructors were not found");
                }
            }
            if (modernSection != null) {
                sectionConstructor = modernSection;
                singleValueContainer = modernSingle;
                legacySingleValueContainer = null;
                legacyBlockRegistry = null;
                legacyBiomeRegistry = null;
                requiresFactory = true;
            } else {
                sectionConstructor = oldSection;
                singleValueContainer = null;
                legacySingleValueContainer = oldSingle;
                legacyBlockRegistry = blockRegistry;
                legacyBiomeRegistry = biomeRegistry;
                requiresFactory = false;
            }
        }

        // The container strategy class; its package moved in newer builds.
        private static Class<?> strategyClass() throws ClassNotFoundException {
            try {
                return Mappings.forName("net.minecraft.world.level.chunk.PalettedContainer$Strategy");
            } catch (ClassNotFoundException ignored) {
                return Mappings.forName("net.minecraft.world.level.chunk.Strategy");
            }
        }

        // A new section in the server's own format, ready to be read from a packet buffer.
        Object newSection(Object factory) throws ReflectiveOperationException {
            if (requiresFactory) {
                return sectionConstructor.newInstance(factory);
            }
            // The section Y of a pre-1.20 section is never read when decoding and re-encoding.
            return sectionConstructor.getParameterCount() == 2 ? sectionConstructor.newInstance(0, legacyBiomeRegistry) : sectionConstructor.newInstance(legacyBiomeRegistry);
        }

        // A one-value block-state container, the smallest encoding of "all of this is stone".
        Object newSingleValueContainer(Object fake, Object strategy) throws ReflectiveOperationException {
            if (requiresFactory) {
                return singleValueContainer.newInstance(fake, strategy);
            }
            return legacySingleValueContainer.newInstance(legacyBlockRegistry, fake, strategy);
        }

        private static Object blockStateRegistry() throws ReflectiveOperationException {
            Class<?> blocks = Mappings.forName("net.minecraft.world.level.block.Block");
            java.lang.reflect.Field field = Mappings.field(blocks, "BLOCK_STATE_REGISTRY");
            return field.get(null);
        }

        private static Object biomeRegistry() throws ReflectiveOperationException {
            Object registryAccess = com.heonezen.raytrace.platform.Game.registryAccess();
            if (registryAccess == null) {
                throw new NoSuchMethodException("the server's registries are not available yet");
            }
            Class<?> resourceKey = Mappings.forName("net.minecraft.resources.ResourceKey");
            Object biomeKey;
            try {
                biomeKey = Mappings.field(Mappings.forName("net.minecraft.core.registries.Registries"), "BIOME").get(null);
            } catch (ClassNotFoundException older) {
                // Before 1.19.3 the registry keys live on Registry itself.
                biomeKey = Mappings.field(Mappings.forName("net.minecraft.core.Registry"), "BIOME_REGISTRY").get(null);
            }
            Class<?> registryAccessClass = Mappings.forName("net.minecraft.core.RegistryAccess");
            // registryOrThrow on 1.20.5 - 1.21.1, lookupOrThrow since 1.21.2. Before 1.21.2 lookupOrThrow also exists but returns a
            // RegistryLookup, which the section constructor does not take, so only a method returning a Registry counts.
            Class<?> registryClass = Mappings.forName("net.minecraft.core.Registry");
            for (String name : new String[]{"registryOrThrow", "lookupOrThrow"}) {
                try {
                    Method method = Mappings.method(registryAccessClass, name, resourceKey);
                    if (registryClass.isAssignableFrom(method.getReturnType())) {
                        return method.invoke(registryAccess, biomeKey);
                    }
                } catch (NoSuchMethodException ignored) {
                    // next name
                }
            }
            throw new NoSuchMethodException("RegistryAccess has no method returning the biome Registry");
        }

        // After a failed setup the next try waits, so an unsupported server does not redo it per chunk.
        private static final long RETRY_DELAY_NANOS = 30_000_000_000L;
        private static volatile boolean failedOnce;
        private static volatile long retryAtNanos;
        // Why the last setup failed, for the startup warning.
        private static volatile String failure = "unknown";

        static ChunkFormat get() {
            ChunkFormat current = instance;
            if (current != null) {
                return current;
            }
            if (failedOnce && System.nanoTime() - retryAtNanos < 0) {
                return null;
            }
            synchronized (ChunkFormat.class) {
                if (instance == null) {
                    if (failedOnce && System.nanoTime() - retryAtNanos < 0) {
                        return null;
                    }
                    try {
                        instance = new ChunkFormat();
                    } catch (Throwable throwable) {
                        // A broken server must disable chunk masking, not crash the plugin.
                        retryAtNanos = System.nanoTime() + RETRY_DELAY_NANOS;
                        failedOnce = true;
                        failure = String.valueOf(throwable instanceof java.lang.reflect.InvocationTargetException wrapped ? wrapped.getCause() : throwable);
                        return null;
                    }
                }
                return instance;
            }
        }
    }

    // Null when the server's chunk format is available, otherwise a short problem description.
    public static String chunkFormatProblem() {
        return ChunkFormat.get() == null ? "the server's chunk classes (LevelChunkSection / PalettedContainer) could not be set up: " + ChunkFormat.failure : null;
    }

    // Whether sections need the engine's PalettedContainerFactory.
    public static boolean palettedContainerFactoryRequired() {
        ChunkFormat format = ChunkFormat.get();
        return format != null && format.requiresFactory;
    }

    // Creates a fresh section in the server's format, for decoding masked chunks in diagnostics.
    public static Object newSectionForRead(Object factory) {
        ChunkFormat format = ChunkFormat.get();
        if (format == null || (format.requiresFactory && factory == null)) {
            return null;
        }
        try {
            return format.newSection(factory);
        } catch (Throwable throwable) {
            return null;
        }
    }

    // Checks that block-update packets and their per-player copy paths exist on this server.
    public static String blockUpdateFormatProblem() {
        try {
            Class<?> packet = Mappings.forName("net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket");
            Mappings.declaredField(packet, "sectionPos");
            if (Mappings.declaredField(packet, "positions").getType() != short[].class) {
                return "the section block-update packet no longer uses a short[] position array";
            }
            Class<?> states = Mappings.declaredField(packet, "states").getType();
            if (!states.isArray() || states.getComponentType().isPrimitive()) {
                return "the section block-update packet no longer uses an object state array";
            }
            Class<?> sectionPos = Mappings.forName("net.minecraft.core.SectionPos");
            Mappings.method(sectionPos, "minBlockX");
            Mappings.method(sectionPos, "minBlockY");
            Mappings.method(sectionPos, "minBlockZ");

            String sectionProblem = SectionUpdates.problem();
            if (sectionProblem != null) {
                return sectionProblem;
            }

            Class<?> blockUpdate = Mappings.forName("net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket");
            Mappings.declaredField(blockUpdate, "pos");
            blockUpdate.getConstructor(Mappings.forName("net.minecraft.core.BlockPos"), Mappings.forName("net.minecraft.world.level.block.state.BlockState"));
            try {
                Class<?> transientBlock = Mappings.forName("net.minecraft.network.protocol.game.ClientboundAddTransientBlockPacket");
                Mappings.declaredField(transientBlock, "pos");
                transientBlock.getConstructor(Mappings.forName("net.minecraft.core.BlockPos"), Mappings.forName("net.minecraft.world.level.block.state.BlockState"));
            } catch (ClassNotFoundException ignored) {
                // Older versions do not have this packet.
            }
            return null;
        } catch (Throwable throwable) {
            return "the block-update packet copies could not be prepared (" + throwable + ")";
        }
    }

    // @return a problem reading entity spawn/remove packets, or null

    public static String entitySpawnSupportProblem() {
        try {
            Class<?> add = Mappings.forName("net.minecraft.network.protocol.game.ClientboundAddEntityPacket");
            Mappings.method(add, "getX");
            Mappings.method(add, "getY");
            Mappings.method(add, "getZ");
            Class<?> type = Mappings.method(add, "getType").getReturnType();
            Mappings.method(type, "getBaseClass");
            Mappings.method(type, "getWidth");
            Mappings.method(type, "getHeight");
            Class<?> remove = Mappings.forName("net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket");
            Method ids = null;
            for (String name : new String[]{"getEntityIds", "entityIds"}) {
                try {
                    ids = Mappings.method(remove, name);
                    break;
                } catch (NoSuchMethodException ignored) {
                    // Some versions expose a record accessor instead of the bean-style getter.
                }
            }
            if (ids == null) {
                return "the remove-entities packet has neither getEntityIds() nor entityIds()";
            }
            Mappings.method(ids.getReturnType(), "toIntArray");
            Mappings.forName("net.minecraft.world.entity.LivingEntity");
            Mappings.forName("net.minecraft.world.entity.player.Player");
            return null;
        } catch (Throwable throwable) {
            return "the entity spawn/remove packet shape could not be read (" + throwable + ")";
        }
    }

    // @return a problem reading effect-packet coordinates, or null

    public static String effectPositionSupportProblem() {
        String[] packets = {"ClientboundSoundPacket", "ClientboundLevelParticlesPacket", "ClientboundExplodePacket", "ClientboundLevelEventPacket", "ClientboundBlockDestructionPacket", "ClientboundBlockEventPacket", "ClientboundBlockEntityDataPacket"};
        for (String name : packets) {
            try {
                Class<?> packet = Mappings.forName("net.minecraft.network.protocol.game." + name);
                if (!hasReadablePosition(packet)) {
                    return "the " + name + " no longer exposes readable coordinates";
                }
            } catch (ClassNotFoundException exception) {
                return "the " + name + " is missing from this server version";
            }
        }
        return null;
    }

    private static boolean hasReadablePosition(Class<?> packet) {
        if (hasCoordinates(packet)) {
            return true;
        }
        for (String name : new String[]{"center", "pos", "position"}) {
            try {
                if (hasCoordinates(field(packet, name).getType())) {
                    return true;
                }
            } catch (RuntimeException ignored) {
                // Not this field - try the next one.
            }
        }
        return false;
    }

    private static boolean hasCoordinates(Class<?> owner) {
        return hasCoordinate(owner, "getX", "x") && hasCoordinate(owner, "getY", "y") && hasCoordinate(owner, "getZ", "z");
    }

    private static boolean hasCoordinate(Class<?> owner, String getter, String field) {
        return hasNumberMethod(owner, getter) || hasNumberMethod(owner, field) || hasNumberField(owner, field);
    }

    private static boolean hasNumberMethod(Class<?> owner, String name) {
        try {
            return isNumber(Mappings.method(owner, name).getReturnType());
        } catch (NoSuchMethodException exception) {
            return false;
        }
    }

    private static boolean hasNumberField(Class<?> owner, String name) {
        try {
            return isNumber(field(owner, name).getType());
        } catch (RuntimeException exception) {
            return false;
        }
    }

    private static boolean isNumber(Class<?> type) {
        return type == byte.class || type == short.class || type == int.class || type == long.class || type == float.class || type == double.class || Number.class.isAssignableFrom(type);
    }

    private static final String[] REMOVE_ID_ACCESSORS = {"getEntityIds", "entityIds"};

    // The entity ids of a remove-entities packet, using either accessor name.
    public static int[] removeEntityIds(Object packet) {
        Class<?> type = packet.getClass();
        for (String name : REMOVE_ID_ACCESSORS) {
            Method method = lookupZeroArgMethod(type, name);
            if (method == NO_METHOD) {
                continue;
            }
            Object ids;
            try {
                ids = method.invoke(packet, NO_ARGS);
            } catch (ReflectiveOperationException exception) {
                throw failure(exception);
            }
            if (ids != null) {
                return (int[]) invoke(ids, "toIntArray");
            }
        }
        throw new MissingMember("No entity id accessor on " + type.getName());
    }

    public static Object withField(Object packet, String name, Object value) {
        return copyWith(packet.getClass(), packet, new String[]{name}, new Object[]{value});
    }

    // Blocks this viewer has already earned; they stay unmasked.
    @FunctionalInterface
    public interface BlockVisibility {
        boolean isVisible(int x, int y, int z);

        // Whether any block of the box (inclusive corners) is earned.
        default boolean anyInBox(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
            for (int x = minX; x <= maxX; x++) {
                for (int z = minZ; z <= maxZ; z++) {
                    for (int y = minY; y <= maxY; y++) {
                        if (isVisible(x, y, z)) {
                            return true;
                        }
                    }
                }
            }
            return false;
        }
    }

    // Masks the chunk data into a private copy (the packet may be shared); null if it cannot be masked.
    public static Object maskChunkData(Object packet, Object factory, int sectionCount, int minY, int[] ceilings, int[] oreCeilings, java.util.function.IntFunction<Object> fakeStateFor, int chunkX, int chunkZ, BlockVisibility visible, java.util.function.Predicate<Object> sensitiveState) {
        try {
            ChunkFormat format = ChunkFormat.get();
            if (format == null || (format.requiresFactory && factory == null)) {
                return null;
            }
            Object chunkData = get(packet, "chunkData");
            byte[] buffer = (byte[]) get(chunkData, "buffer");
            byte[] masked = maskChunkBuffer(format, buffer, factory, sectionCount, minY, ceilings, oreCeilings, fakeStateFor, chunkX, chunkZ, visible, sensitiveState);
            if (masked == null) {
                return null;
            }
            List<Object> blockEntities = filteredBlockEntities(chunkData, oreCeilings != null ? oreCeilings : ceilings, chunkX, chunkZ, visible);
            Object copy = copyChunkPacket(packet, chunkData, masked, blockEntities);
            if (copy != null) {
                return copy;
            }
            set(chunkData, "buffer", masked);
            if (blockEntities != null) {
                set(chunkData, "blockEntitiesData", blockEntities);
            }
            return packet;
        } catch (Throwable throwable) {
            return null;
        }
    }

    // A private copy of the chunk packet carrying the masked data, or null if it cannot be built.
    private static Object copyChunkPacket(Object packet, Object chunkData, byte[] masked, List<Object> blockEntities) {
        try {
            Object dataCopy = blockEntities != null
                    ? copyWith(chunkData.getClass(), chunkData, new String[]{"buffer", "blockEntitiesData"}, new Object[]{masked, blockEntities})
                    : copyWith(chunkData.getClass(), chunkData, new String[]{"buffer"}, new Object[]{masked});
            if (dataCopy == null) {
                return null;
            }
            // The packet itself is a record on 26.x: copyWith rebuilds it through its canonical constructor.
            return copyWith(packet.getClass(), packet, new String[]{"chunkData"}, new Object[]{dataCopy});
        } catch (Throwable throwable) {
            return null;
        }
    }

    // The block entities the viewer may receive, as a new list, or null when every entry is kept (or the list cannot be read).
    private static List<Object> filteredBlockEntities(Object chunkData, int[] ceilings, int chunkX, int chunkZ, BlockVisibility visible) {
        try {
            Object value = get(chunkData, "blockEntitiesData");
            if (!(value instanceof List<?> entities) || entities.isEmpty()) {
                return null;
            }
            int baseX = chunkX << 4;
            int baseZ = chunkZ << 4;
            List<Object> kept = null;
            int size = entities.size();
            for (int i = 0; i < size; i++) {
                Object info = entities.get(i);
                // Position is packed as section-relative X/Z plus absolute Y.
                int packed = getInt(info, "packedXZ");
                int y = getInt(info, "y");
                int x = (packed >> 4) & 15;
                int z = packed & 15;
                boolean hide = y < ceilings[x * 16 + z] && (visible == null || !visible.isVisible(baseX + x, y, baseZ + z));
                if (hide) {
                    if (kept == null) {
                        kept = new ArrayList<>(entities.subList(0, i));
                    }
                } else if (kept != null) {
                    kept.add(info);
                }
            }
            return kept;
        } catch (Throwable throwable) {
            // Leave the block entities alone; a leftover one is better than a broken packet.
            return null;
        }
    }

    // A shallow clone for packet classes without a copy constructor.
    private record ShallowCopier(Constructor<?> constructor, Field[] fields) {}

    private static final ShallowCopier NO_COPIER = new ShallowCopier(null, new Field[0]);

    private static final ClassValue<ShallowCopier> COPIERS = new ClassValue<>() {
        @Override
        protected ShallowCopier computeValue(Class<?> type) {
            if (type.isRecord() || type.isHidden() || type.isArray() || type.isInterface()) {
                return NO_COPIER;
            }
            try {
                Class<?> factoryClass = Class.forName("sun.reflect.ReflectionFactory");
                Object factory = factoryClass.getMethod("getReflectionFactory").invoke(null);
                Constructor<?> constructor = (Constructor<?>) factoryClass.getMethod("newConstructorForSerialization", Class.class, Constructor.class).invoke(factory, type, Object.class.getDeclaredConstructor());
                constructor.setAccessible(true);
                List<Field> fields = new ArrayList<>();
                for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
                    for (Field field : current.getDeclaredFields()) {
                        if (java.lang.reflect.Modifier.isStatic(field.getModifiers())) {
                            continue;
                        }
                        field.setAccessible(true);
                        fields.add(field);
                    }
                }
                return new ShallowCopier(constructor, fields.toArray(new Field[0]));
            } catch (Throwable throwable) {
                return NO_COPIER;
            }
        }
    };

    // A record's canonical constructor and the fields behind its components, in component order.
    private record RecordCopier(Constructor<?> constructor, Field[] fields) {}

    private static final RecordCopier NO_RECORD_COPIER = new RecordCopier(null, new Field[0]);

    private static final ClassValue<RecordCopier> RECORD_COPIERS = new ClassValue<>() {
        @Override
        protected RecordCopier computeValue(Class<?> type) {
            if (!type.isRecord()) {
                return NO_RECORD_COPIER;
            }
            try {
                java.lang.reflect.RecordComponent[] components = type.getRecordComponents();
                Class<?>[] types = new Class<?>[components.length];
                Field[] fields = new Field[components.length];
                for (int i = 0; i < components.length; i++) {
                    types[i] = components[i].getType();
                    fields[i] = type.getDeclaredField(components[i].getName());
                    fields[i].setAccessible(true);
                }
                Constructor<?> constructor = type.getDeclaredConstructor(types);
                constructor.setAccessible(true);
                return new RecordCopier(constructor, fields);
            } catch (Throwable throwable) {
                return NO_RECORD_COPIER;
            }
        }
    };

    // A copy of original (or, when original is null, a new object of the type) with the fields of these Mojang names set to these
    // values and every other field copied over. Plain classes are copied field by field without running a constructor; records
    // (the newer game versions make some packets records) are rebuilt through their canonical constructor. Null when neither works.
    static Object copyWith(Class<?> type, Object original, String[] names, Object[] values) {
        try {
            if (type.isRecord()) {
                RecordCopier copier = RECORD_COPIERS.get(type);
                if (copier == NO_RECORD_COPIER) {
                    return null;
                }
                Field[] fields = copier.fields();
                Object[] arguments = new Object[fields.length];
                for (int i = 0; i < fields.length; i++) {
                    arguments[i] = original != null ? fields[i].get(original) : defaultValue(fields[i].getType());
                }
                for (int n = 0; n < names.length; n++) {
                    String runtime = runtimeFieldName(type, names[n]);
                    boolean placed = false;
                    for (int i = 0; i < fields.length && runtime != null; i++) {
                        if (fields[i].getName().equals(runtime)) {
                            arguments[i] = values[n];
                            placed = true;
                            break;
                        }
                    }
                    if (!placed) {
                        return null;
                    }
                }
                return copier.constructor().newInstance(arguments);
            }
            ShallowCopier copier = COPIERS.get(type);
            if (copier == NO_COPIER) {
                return null;
            }
            Object copy = copier.constructor().newInstance();
            if (original != null) {
                for (Field field : copier.fields()) {
                    field.set(copy, field.get(original));
                }
            }
            for (int n = 0; n < names.length; n++) {
                set(copy, names[n], values[n]);
            }
            return copy;
        } catch (Throwable throwable) {
            return null;
        }
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) {
            return null;
        }
        if (type == boolean.class) {
            return Boolean.FALSE;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == double.class) {
            return 0.0;
        }
        if (type == float.class) {
            return 0.0F;
        }
        if (type == char.class) {
            return (char) 0;
        }
        if (type == byte.class) {
            return (byte) 0;
        }
        if (type == short.class) {
            return (short) 0;
        }
        return 0;
    }

    // Masks raw chunk bytes; also used by the self-check.
    public static byte[] maskChunkBuffer(Object factory, byte[] buffer, int sectionCount, int minY, int[] ceilings, java.util.function.IntFunction<Object> fakeStateFor) {
        return maskChunkBuffer(factory, buffer, sectionCount, minY, ceilings, fakeStateFor, 0, 0, null);
    }

    // Same as above, with chunk coordinates and the viewer's already-earned blocks.
    public static byte[] maskChunkBuffer(Object factory, byte[] buffer, int sectionCount, int minY, int[] ceilings, java.util.function.IntFunction<Object> fakeStateFor, int chunkX, int chunkZ, BlockVisibility visible) {
        return maskChunkBuffer(factory, buffer, sectionCount, minY, ceilings, ceilings, fakeStateFor, chunkX, chunkZ, visible, null);
    }

    // Rewrites hidden sections with the server's reader/writer and recalculates block counts.
    public static byte[] maskChunkBuffer(Object factory, byte[] buffer, int sectionCount, int minY, int[] ceilings, int[] oreCeilings, java.util.function.IntFunction<Object> fakeStateFor, int chunkX, int chunkZ, BlockVisibility visible, java.util.function.Predicate<Object> sensitiveState) {
        ChunkFormat format = ChunkFormat.get();
        if (format == null || (format.requiresFactory && factory == null) || buffer == null) {
            return null;
        }
        return maskChunkBuffer(format, buffer, factory, sectionCount, minY, ceilings, oreCeilings, fakeStateFor, chunkX, chunkZ, visible, sensitiveState);
    }

    private static byte[] maskChunkBuffer(ChunkFormat format, byte[] buffer, Object factory, int sectionCount, int minY, int[] ceilings, int[] oreCeilings, java.util.function.IntFunction<Object> fakeStateFor, int chunkX, int chunkZ, BlockVisibility visible, java.util.function.Predicate<Object> sensitiveState) {
        Object in;
        Object out;
        ByteBuf target = Unpooled.buffer(buffer.length + 64);
        ByteBuf source = Unpooled.wrappedBuffer(buffer);
        int baseX = chunkX << 4;
        int baseZ = chunkZ << 4;
        try {
            in = format.bufferConstructor.newInstance(source);
            out = format.bufferConstructor.newInstance(target);
        } catch (ReflectiveOperationException exception) {
            target.release();
            return null;
        }
        int[] maskTop = new int[256];
        int[] oreTop = new int[256];
        Object[] fakeByY = new Object[16];
        int maskedTop = Integer.MIN_VALUE;
        for (int index = 0; index < 256; index++) {
            maskedTop = Math.max(maskedTop, oreCeilings == null ? ceilings[index] : Math.max(ceilings[index], oreCeilings[index]));
        }
        try {
            for (int section = 0; section < sectionCount; section++) {
                int baseY = minY + section * 16;
                if (baseY >= maskedTop) {
                    break;
                }
                Object chunkSection = format.newSection(factory);
                int sectionStart = source.readerIndex();
                format.read(chunkSection, in);
                int sectionEnd = source.readerIndex();

                // Masked range of each column in this section.
                boolean fullyMasked = true;
                boolean anyMasked = false;
                for (int x = 0; x < 16; x++) {
                    for (int z = 0; z < 16; z++) {
                        int index = x * 16 + z;
                        int top = Math.min(ceilings[index], baseY + 16);
                        if (top < baseY) {
                            top = baseY;
                        }
                        int hardTop = Math.min(oreCeilings == null ? top : oreCeilings[index], baseY + 16);
                        if (hardTop < top) {
                            hardTop = top;
                        }
                        maskTop[index] = top;
                        oreTop[index] = hardTop;
                        if (hardTop > baseY) {
                            anyMasked = true;
                        }
                        if (top != baseY + 16) {
                            fullyMasked = false;
                        }
                    }
                }

                if (anyMasked) {
                    for (int offset = 0; offset < 16; offset++) {
                        fakeByY[offset] = fakeStateFor.apply(baseY + offset);
                    }
                    Object states = format.states(chunkSection);
                    // The single-value shortcut needs no earned blocks in this section.
                    if (fullyMasked && (visible == null || !anyVisible(visible, baseX, baseY, baseZ))) {
                        Object fake = fakeByY[0];
                        if (fake != null && fake == fakeByY[15]) {
                            // The whole section is one fake block: encode a single-value container.
                            Object single = format.newSingleValueContainer(fake, format.strategyField.get(states));
                            set(chunkSection, "states", single);
                            format.recalc(chunkSection);
                        } else {
                            maskBlocks(format, states, maskTop, oreTop, baseY, baseX, baseZ, fakeByY, visible, sensitiveState);
                            format.recalc(chunkSection);
                        }
                    } else {
                        maskBlocks(format, states, maskTop, oreTop, baseY, baseX, baseZ, fakeByY, visible, sensitiveState);
                        format.recalc(chunkSection);
                    }
                }
                if (anyMasked) {
                    format.write(chunkSection, out);
                } else {
                    // Nothing in this section changes: copy the bytes the server wrote instead of re-encoding the same data.
                    target.writeBytes(source, sectionStart, sectionEnd - sectionStart);
                }
            }
            if (source.isReadable()) {
                // Never cut a chunk short: extra sections (height mismatch on a world change) pass unchanged.
                target.writeBytes(source);
            }
        } catch (Throwable throwable) {
            target.release();
            source.release();
            return null;
        }
        byte[] result = new byte[target.readableBytes()];
        target.readBytes(result);
        target.release();
        source.release();
        return result;
    }

    // Whether the viewer has already earned any block in this section.
    private static boolean anyVisible(BlockVisibility visible, int baseX, int baseY, int baseZ) {
        return visible.anyInBox(baseX, baseY, baseZ, baseX + 15, baseY + 15, baseZ + 15);
    }

    // Replaces each block below its column's ceiling with the fake block unless the viewer has already earned it.
    private static void maskBlocks(ChunkFormat format, Object states, int[] maskTop, int[] oreTop, int baseY, int baseX, int baseZ, Object[] fakeByY, BlockVisibility visible, java.util.function.Predicate<Object> sensitiveState) throws Throwable {
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                int index = x * 16 + z;
                int top = maskTop[index];
                for (int worldY = baseY; worldY < top; worldY++) {
                    if (visible != null && visible.isVisible(baseX + x, worldY, baseZ + z)) {
                        continue;
                    }
                    Object fake = fakeByY[worldY - baseY];
                    if (fake == null) {
                        continue;
                    }
                    if (format.getAndSetHandle != null) {
                        Object ignored = (Object) format.getAndSetHandle.invokeExact(states, x, worldY - baseY, z, fake);
                    } else {
                        format.getAndSet.invoke(states, x, worldY - baseY, z, fake);
                    }
                }
                int hardTop = oreTop[index];
                if (sensitiveState == null) {
                    continue;
                }
                // Inside the soil buffer, keep natural terrain visible but hide ores, containers and block-entity blocks until the player earns the cell.
                for (int worldY = top; worldY < hardTop; worldY++) {
                    if (visible != null && visible.isVisible(baseX + x, worldY, baseZ + z)) {
                        continue;
                    }
                    Object state = format.getHandle != null ? (Object) format.getHandle.invokeExact(states, x, worldY - baseY, z) : format.get.invoke(states, x, worldY - baseY, z);
                    if (state == null || !sensitiveState.test(state)) {
                        continue;
                    }
                    Object fake = fakeByY[worldY - baseY];
                    if (fake != null) {
                        if (format.getAndSetHandle != null) {
                            Object ignored = (Object) format.getAndSetHandle.invokeExact(states, x, worldY - baseY, z, fake);
                        } else {
                            format.getAndSet.invoke(states, x, worldY - baseY, z, fake);
                        }
                    }
                }
            }
        }
    }

}
