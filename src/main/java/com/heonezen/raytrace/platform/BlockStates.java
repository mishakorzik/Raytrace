package com.heonezen.raytrace.platform;

import com.heonezen.raytrace.util.IdentityFlags;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

// The server's blocks by name, and what each block state is to the engine (ore, soil, wood, air, fluid). Block names are the
// registry paths upper-cased, the way Bukkit names its materials ("minecraft:deepslate_diamond_ore" is DEEPSLATE_DIAMOND_ORE),
// so the plugin's name lists apply unchanged. Every state is classified once at start-up; afterwards a lookup is an identity probe.
public final class BlockStates {

    public static final int SENSITIVE = 1;
    public static final int SOFT_SURFACE = 1 << 1;
    public static final int VEGETATION = 1 << 2;
    public static final int AIR = 1 << 3;
    public static final int FLUID = 1 << 4;
    // Thin blocks the client draws see-through (glass panes, iron and copper bars): they never hide what is behind them.
    public static final int SEE_THROUGH = 1 << 5;
    // Set on every classified state, so a state with no other flag still reads as known.
    private static final int KNOWN = 1 << 7;

    // Blocks that reveal something valuable when seen through a wall: ores, containers, spawners and similar block entities.
    // By name: trial spawners, vaults, decorated pots and suspicious blocks do not exist on every version.
    static final Set<String> SENSITIVE_NAMES = Set.of("ANCIENT_DEBRIS", "CHEST", "TRAPPED_CHEST", "BARREL", "ENDER_CHEST", "HOPPER", "DISPENSER", "DROPPER", "FURNACE", "BLAST_FURNACE", "SMOKER", "BREWING_STAND", "BEACON", "ENCHANTING_TABLE", "SPAWNER", "TRIAL_SPAWNER", "VAULT", "DECORATED_POT", "SUSPICIOUS_SAND", "SUSPICIOUS_GRAVEL", "DRAGON_EGG", "RAW_IRON_BLOCK", "RAW_COPPER_BLOCK", "RAW_GOLD_BLOCK");
    // Surface blocks treated as soil: the walkable layer that stays real under the surface buffer.
    static final Set<String> SOFT_SURFACE_NAMES = Set.of("DIRT", "GRASS_BLOCK", "PODZOL", "MYCELIUM", "COARSE_DIRT", "ROOTED_DIRT", "MUD", "SAND", "RED_SAND", "GRAVEL", "CLAY", "SNOW", "SNOW_BLOCK", "POWDER_SNOW", "ICE", "PACKED_ICE", "BLUE_ICE", "MAGMA_BLOCK", "SOUL_SAND", "SOUL_SOIL", "FARMLAND", "DIRT_PATH", "MOSS_BLOCK");
    static final Set<String> WOODY_NAMES = Set.of("BAMBOO", "BAMBOO_BLOCK", "MANGROVE_ROOTS", "MUDDY_MANGROVE_ROOTS", "MUSHROOM_STEM", "CACTUS");
    static final Set<String> AIR_NAMES = Set.of("AIR", "CAVE_AIR", "VOID_AIR");
    static final Set<String> FLUID_NAMES = Set.of("WATER", "LAVA", "BUBBLE_COLUMN");

    private static final MethodType OBJ_TO_OBJ = MethodType.methodType(Object.class, Object.class);

    private static final class Access {
        static final Class<?> BLOCK = Handles.type("net.minecraft.world.level.block.Block");
        static final Class<?> STATE_BASE = Handles.type("net.minecraft.world.level.block.state.BlockBehaviour$BlockStateBase");
        static final Class<?> REGISTRY = Handles.type("net.minecraft.core.Registry");
        static final MethodHandle GET_BLOCK = Handles.getter(STATE_BASE, OBJ_TO_OBJ, "getBlock");
        static final MethodHandle DEFAULT_STATE = Handles.getter(BLOCK, OBJ_TO_OBJ, "defaultBlockState");
        static final MethodHandle KEY_OF = Handles.virtual(REGISTRY, MethodType.methodType(Object.class, Object.class, Object.class), new Class<?>[]{Object.class}, "getKey");

        // BuiltInRegistries.BLOCK since 1.19.3, Registry.BLOCK before.
        static Object blockRegistry() {
            Object registry = Handles.staticValue("net.minecraft.core.registries.BuiltInRegistries", "BLOCK");
            return registry != null ? registry : Handles.staticValue("net.minecraft.core.Registry", "BLOCK");
        }

        static Object stateRegistry() {
            return Handles.staticValue(BLOCK, "BLOCK_STATE_REGISTRY");
        }
    }

    private static volatile IdentityFlags flags;
    // States that were not there at start-up (a mod adding some later): classified on first sight.
    private static final ConcurrentHashMap<Object, Integer> LATE = new ConcurrentHashMap<>();
    // Block names ("minecraft:stone") and their blocks.
    private static volatile Map<String, Object> blocksByName = Map.of();
    private static final Map<Object, String> NAMES = new ConcurrentHashMap<>();
    private static volatile Object[] airStates = new Object[0];
    private static volatile String problem = "the block registry has not been read yet";

    private BlockStates() {}

    // Reads every block and block state once (server start, after the registries are complete). Returns a problem or null.
    public static synchronized String init() {
        try {
            Object registry = Access.blockRegistry();
            if (registry == null || Access.KEY_OF == null || Access.GET_BLOCK == null || Access.DEFAULT_STATE == null) {
                problem = "the block registry or Block.defaultBlockState / BlockState.getBlock was not found";
                return problem;
            }
            Map<String, Object> byName = new HashMap<>();
            Map<Object, Integer> blockFlags = new java.util.IdentityHashMap<>();
            for (Object block : (Iterable<?>) registry) {
                Object key = (Object) Access.KEY_OF.invokeExact(registry, block);
                if (key == null) {
                    continue;
                }
                String id = key.toString().toLowerCase(Locale.ROOT);
                byName.put(id, block);
                String name = materialName(id);
                NAMES.put(block, name);
                blockFlags.put(block, classify(name));
            }
            IdentityFlags.Builder builder = new IdentityFlags.Builder();
            Object states = Access.stateRegistry();
            if (states instanceof Iterable<?> iterable) {
                for (Object state : iterable) {
                    Object block = (Object) Access.GET_BLOCK.invokeExact(state);
                    Integer value = blockFlags.get(block);
                    builder.put(state, (value == null ? 0 : value) | KNOWN);
                }
            }
            flags = builder.build();
            blocksByName = Map.copyOf(byName);
            java.util.List<Object> air = new java.util.ArrayList<>(3);
            for (String name : new String[]{"minecraft:air", "minecraft:cave_air", "minecraft:void_air"}) {
                Object block = byName.get(name);
                if (block != null) {
                    air.add((Object) Access.DEFAULT_STATE.invokeExact(block));
                }
            }
            airStates = air.toArray();
            problem = byName.isEmpty() ? "the block registry is empty" : (flags.size() == 0 ? "Block.BLOCK_STATE_REGISTRY could not be read" : null);
        } catch (Throwable throwable) {
            problem = "the block registry could not be read: " + throwable;
        }
        return problem;
    }

    // Why blocks cannot be classified, or null.
    public static String problem() {
        return problem;
    }

    // "minecraft:deepslate_diamond_ore" -> "DEEPSLATE_DIAMOND_ORE"; other namespaces keep only their path as well.
    static String materialName(String id) {
        int colon = id.indexOf(':');
        return (colon >= 0 ? id.substring(colon + 1) : id).toUpperCase(Locale.ROOT);
    }

    // The flags a block of this material-style name gets.
    public static int classify(String name) {
        int value = 0;
        if (name.endsWith("_ORE") || name.endsWith("SHULKER_BOX") || SENSITIVE_NAMES.contains(name)) {
            value |= SENSITIVE;
        }
        if (SOFT_SURFACE_NAMES.contains(name)) {
            value |= SOFT_SURFACE;
        }
        if (name.endsWith("_LOG") || name.endsWith("_WOOD") || name.endsWith("_STEM") || name.endsWith("_HYPHAE") || name.endsWith("_LEAVES") || WOODY_NAMES.contains(name)) {
            value |= VEGETATION;
        }
        if (AIR_NAMES.contains(name)) {
            value |= AIR;
        }
        if (FLUID_NAMES.contains(name)) {
            value |= FLUID;
        }
        if (isSeeThroughName(name)) {
            value |= SEE_THROUGH;
        }
        return value;
    }

    // Glass panes of every colour ("GLASS_PANE", "RED_STAINED_GLASS_PANE") and bars ("IRON_BARS", "WAXED_COPPER_BARS"). Doors and
    // trapdoors are partial blocks too, but the client draws them solid, so they keep hiding what is behind them.
    public static boolean isSeeThroughName(String name) {
        return name.endsWith("_PANE") || name.endsWith("_BARS");
    }

    // The flags of a block state; 0 for null or a state that cannot be classified.
    public static int flagsOf(Object state) {
        if (state == null) {
            return 0;
        }
        IdentityFlags table = flags;
        if (table != null) {
            int value = table.get(state);
            if (value != IdentityFlags.MISSING) {
                return value;
            }
        }
        Integer late = LATE.get(state);
        if (late != null) {
            return late;
        }
        int value = KNOWN;
        try {
            Object block = (Object) Access.GET_BLOCK.invokeExact(state);
            String name = NAMES.get(block);
            if (name != null) {
                value |= classify(name);
            } else {
                // A block that was not registered at start-up: unknown, so treated as valuable (the safe answer).
                value |= SENSITIVE;
            }
        } catch (Throwable throwable) {
            value |= SENSITIVE;
        }
        if (LATE.size() < 65_536) {
            LATE.put(state, value);
        }
        return value;
    }

    public static boolean has(Object state, int flag) {
        return (flagsOf(state) & flag) != 0;
    }

    // The default state of the block a config value names ("STONE", "stone", "minecraft:stone"), or null.
    public static Object defaultState(String configName) {
        if (configName == null) {
            return null;
        }
        String id = configName.trim().toLowerCase(Locale.ROOT);
        if (id.isEmpty()) {
            return null;
        }
        if (id.indexOf(':') < 0) {
            id = "minecraft:" + id;
        }
        Object block = blocksByName.get(id);
        if (block == null) {
            return null;
        }
        try {
            return (Object) Access.DEFAULT_STATE.invokeExact(block);
        } catch (Throwable throwable) {
            return null;
        }
    }

    // Whether the block registry has been read (config values can be checked against it).
    public static boolean ready() {
        return !blocksByName.isEmpty();
    }

    // The three air states (air, cave air, void air) of this server.
    public static Object[] airStates() {
        return airStates;
    }
}
