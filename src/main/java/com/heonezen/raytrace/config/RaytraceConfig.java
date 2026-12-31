package com.heonezen.raytrace.config;

import com.heonezen.raytrace.platform.BlockStates;
import com.heonezen.raytrace.platform.GameWorld;
import com.heonezen.raytrace.platform.Log;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;

// Loads config.yml into immutable settings and reloads it on demand.
public final class RaytraceConfig {

    private static final int MIN_GRID_SIZE = 1;
    private static final int MAX_BLOCK_GRID_SIZE = 16;
    private static final int MAX_ENTITY_GRID_SIZE = 16;
    private static final int DEFAULT_BLOCK_GRID_SIZE = 8;
    private static final int DEFAULT_ENTITY_GRID_SIZE = 8;
    // Defaults must match the bundled config.yml: a missing key falls back to these, not to the jar's file.
    private static final int DEFAULT_SURFACE_BUFFER = 4;

    private static final List<String> DEFAULT_IMPORTANT_SOUNDS = List.of("explode", "explosion", "ender_dragon", "end_crystal", "wither", "end_portal", "beacon", "raid", "bell");

    private static final WorldSettings DISABLED = new WorldSettings(false, List.of(), false, false, false, false, false, DEFAULT_SURFACE_BUFFER);

    // The bundled default configuration, inside the jar.
    public static final String DEFAULT_RESOURCE = "raytrace/config.yml";

    // Where config.yml lives (config/raytrace/config.yml of the server), or null for a configuration built in memory.
    private final Path file;
    // Whether a block id names a block of this server.
    private final Predicate<String> blockExists;

    // Whether a configuration has been applied at least once.
    private volatile boolean loaded;

    private volatile Map<String, WorldSettings> worlds = Map.of();
    private volatile boolean hideEffects = true;
    private volatile double farSoundDistance = 48.0;
    private volatile String[] importantSounds = DEFAULT_IMPORTANT_SOUNDS.toArray(new String[0]);
    // Scan limits; config.yml explains each of them.
    private static final int DEFAULT_MAX_STEPS = 170_000;
    private static final int DEFAULT_TARGET_RAYS = 2_800;
    private static final int DEFAULT_MAX_REVEALED = 65_536;
    private static final long DEFAULT_SCAN_MICROS = 2_000L;
    private static final long DEFAULT_SCAN_MICROS_PER_TICK = 9_000L;
    private static final long DEFAULT_ENTITY_SCAN_MICROS = 500L;
    private static final long DEFAULT_ENTITY_SCAN_MICROS_PER_TICK = 4_000L;

    private volatile boolean hideLocatorPositions = true;
    private volatile boolean checkForUpdate = true;
    // The grids section as the file has it (the start-up ray coverage check runs with it), or null.
    private volatile YamlSection gridsSection;
    private volatile GridSettings grids = new GridSettings(new GridSettings.BlockGrid(DEFAULT_BLOCK_GRID_SIZE, 1, 2L, 1.2, 6.0, 4.0, DEFAULT_MAX_STEPS, DEFAULT_TARGET_RAYS, DEFAULT_MAX_REVEALED, DEFAULT_SCAN_MICROS, DEFAULT_SCAN_MICROS_PER_TICK, 1), new GridSettings.EntityGrid(8, 2L, 128.0, 1, DEFAULT_ENTITY_SCAN_MICROS, DEFAULT_ENTITY_SCAN_MICROS_PER_TICK));

    // Reads config.yml from this file, writing the bundled default there first when it does not exist.
    public RaytraceConfig(Path file) {
        this.file = file;
        this.blockExists = RaytraceConfig::serverHasBlock;
        reload();
    }

    // Builds the settings from a parsed configuration, without a file (self-checks and tests). Every block id is accepted.
    public RaytraceConfig(YamlSection config) {
        this(config, id -> true);
    }

    public RaytraceConfig(YamlSection config, Predicate<String> blockExists) {
        this.file = null;
        this.blockExists = blockExists;
        apply(config);
    }

    private static boolean serverHasBlock(String id) {
        // Before the block registry is read every id passes; the engine resolves them again when it needs them.
        return !BlockStates.ready() || BlockStates.defaultState(id) != null;
    }

    public boolean reload() {
        if (file == null) {
            return loaded;
        }
        YamlSection config;
        try {
            saveDefaultConfig();
            try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                config = YamlSection.parse(reader);
            }
        } catch (IOException | RuntimeException exception) {
            // A file that cannot be read or parsed is the user's to fix: its line, not a stack trace. Anything else is a fault here.
            if (exception instanceof IOException || exception instanceof org.yaml.snakeyaml.error.YAMLException || exception instanceof IllegalArgumentException) {
                Log.severe(YamlErrors.explain(exception));
            } else {
                Log.severe(YamlErrors.explain(exception), exception);
            }
            if (loaded) {
                Log.severe("The previous settings stay active.");
                return false;
            }
            // First load: run on the bundled defaults rather than leaving every world unprotected.
            config = bundledDefaults();
            if (config == null) {
                return false;
            }
            Log.severe("Raytrace runs on its built-in default settings until config.yml is fixed.");
        }
        return apply(config);
    }

    // Writes the bundled config.yml next to the server's other configs, unless one is there already.
    private void saveDefaultConfig() throws IOException {
        if (Files.exists(file)) {
            return;
        }
        Files.createDirectories(file.toAbsolutePath().getParent());
        try (InputStream stream = RaytraceConfig.class.getClassLoader().getResourceAsStream(DEFAULT_RESOURCE)) {
            if (stream == null) {
                throw new IOException("the bundled " + DEFAULT_RESOURCE + " is missing from the jar");
            }
            Files.copy(stream, file);
        }
    }

    // Parses everything first, so a malformed reload never leaves the mod with a half-updated mix of old and new settings.
    private boolean apply(YamlSection config) {
        if (!worlds.isEmpty() && !config.contains("worlds")) {
            Log.warning("config.yml has no 'worlds' section; the previous settings stay active.");
            return false;
        }

        Map<String, WorldSettings> parsedWorlds = parseWorlds(config);
        boolean parsedHideEffects = booleanSetting(config, "", "hide-effects", true);
        boolean parsedHideLocator = booleanSetting(config, "", "hide-locator-positions", true);
        boolean parsedCheckForUpdate = booleanSetting(config, "", "check-for-update", true);
        double parsedFarSoundDistance = doubleSetting(config, "", "far-sound-distance", 48.0, 1.0, 128.0);
        String[] parsedImportantSounds = parseImportantSounds(config);
        GridSettings parsedGrids = parseGrids(config);

        YamlSection parsedGridsSection = config.getSection("grids");
        this.gridsSection = parsedGridsSection == null ? null : YamlSection.of(parsedGridsSection.asMap());
        // Insertion order kept: the start-up log lists the worlds in the order the file does.
        this.worlds = Collections.unmodifiableMap(new LinkedHashMap<>(parsedWorlds));
        this.hideEffects = parsedHideEffects;
        this.hideLocatorPositions = parsedHideLocator;
        this.checkForUpdate = parsedCheckForUpdate;
        this.farSoundDistance = parsedFarSoundDistance;
        this.importantSounds = parsedImportantSounds;
        this.grids = parsedGrids;
        this.loaded = true;
        return true;
    }

    // The config.yml that ships inside the jar, or null if it cannot be read.
    public static YamlSection bundledDefaults() {
        try (InputStream stream = RaytraceConfig.class.getClassLoader().getResourceAsStream(DEFAULT_RESOURCE)) {
            if (stream == null) {
                return null;
            }
            return YamlSection.parse(new InputStreamReader(stream, StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException exception) {
            return null;
        }
    }

    private static String[] parseImportantSounds(YamlSection config) {
        if (!config.contains("important-sounds")) {
            return DEFAULT_IMPORTANT_SOUNDS.toArray(new String[0]);
        }
        List<String> result = new ArrayList<>();
        for (String entry : config.getStringList("important-sounds")) {
            if (entry == null) {
                continue;
            }
            String value = entry.trim().toLowerCase(Locale.ROOT);
            if (!value.isEmpty()) {
                result.add(value);
            }
        }
        return result.toArray(new String[0]);
    }

    private Map<String, WorldSettings> parseWorlds(YamlSection config) {
        Map<String, WorldSettings> result = new LinkedHashMap<>();
        YamlSection worldsSection = config.getSection("worlds");
        if (worldsSection == null || worldsSection.getKeys().isEmpty()) {
            Log.warning("config.yml has no worlds listed under 'worlds'; Raytrace protects no world.");
            return result;
        }

        for (String worldName : worldsSection.getKeys()) {
            YamlSection section = worldsSection.getSection(worldName);
            if (section == null) {
                Log.warning("worlds." + worldName + " is not a section of options; that world is not protected.");
                continue;
            }
            String path = "worlds." + worldName + ".";
            // A world that is listed is meant to be protected: a missing 'enabled' means on.
            boolean enabled = booleanSetting(section, path, "enabled", true);
            List<LayerBand> bands = parseLayers(section.getMapList("layers"), worldName);
            boolean hideMobs = booleanSetting(section, path, "hide-mobs", true);
            boolean hidePlayers = booleanSetting(section, path, "hide-players", true);
            boolean hideVehicles = booleanSetting(section, path, "hide-vehicles", true);
            boolean hideDecorations = booleanSetting(section, path, "hide-decorations", true);
            boolean hideItems = booleanSetting(section, path, "hide-items", true);
            boolean hideProjectiles = booleanSetting(section, path, "hide-projectiles", true);
            boolean hideMisc = booleanSetting(section, path, "hide-misc", true);
            int surfaceBuffer = intSetting(section, path, "surface-buffer", DEFAULT_SURFACE_BUFFER, -1, 64);
            if (enabled && bands.isEmpty() && !hideMobs && !hidePlayers && !hideVehicles && !hideDecorations && !hideItems && !hideProjectiles && !hideMisc) {
                Log.warning("World '" + worldName + "' is enabled but protects nothing.");
            }
            result.put(worldName, new WorldSettings(enabled, bands, hideMobs, hidePlayers, hideVehicles, hideDecorations, hideItems, hideProjectiles, hideMisc, surfaceBuffer));
        }
        return result;
    }

    private List<LayerBand> parseLayers(List<Map<?, ?>> rawLayers, String worldName) {
        List<LayerBand> bands = new ArrayList<>();
        for (Map<?, ?> rawLayer : rawLayers) {
            Object belowY = rawLayer.get("below-y");
            Object block = rawLayer.get("block");
            if (!(belowY instanceof Number number) || block == null) {
                Log.warning("Skipping malformed layer for world '" + worldName + "': " + rawLayer);
                continue;
            }
            String id = blockId(String.valueOf(block));
            if (id == null || !blockExists.test(id)) {
                Log.warning("Unknown block '" + block + "' in world '" + worldName + "'; skipped.");
                continue;
            }
            bands.add(new LayerBand(number.intValue(), id));
        }
        return bands;
    }

    // "STONE", "stone" or "minecraft:stone" -> "minecraft:stone"; null for something that cannot be a block id.
    public static String blockId(String value) {
        String id = value.trim().toLowerCase(Locale.ROOT);
        if (id.isEmpty()) {
            return null;
        }
        if (id.indexOf(':') < 0) {
            id = "minecraft:" + id;
        }
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            boolean allowed = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-' || c == '.' || c == '/' || c == ':';
            if (!allowed) {
                return null;
            }
        }
        return id.indexOf(':') == id.lastIndexOf(':') ? id : null;
    }

    private GridSettings parseGrids(YamlSection config) {
        YamlSection gridsSection = config.getSection("grids");
        YamlSection blocks = gridsSection == null ? null : gridsSection.getSection("blocks");
        YamlSection entities = gridsSection == null ? null : gridsSection.getSection("entities");

        String b = "grids.blocks.";
        String e = "grids.entities.";
        int blockSize = intSetting(blocks, b, "size", DEFAULT_BLOCK_GRID_SIZE, MIN_GRID_SIZE, MAX_BLOCK_GRID_SIZE);
        // Walking further than entities.occlusion-blocks reveals nothing more.
        int grace = intSetting(blocks, b, "occlusion-grace-blocks", 1, 1, 8);
        int blockScanTicks = intSetting(blocks, b, "scan-ticks", 2, 1, 20);
        double moveThreshold = doubleSetting(blocks, b, "move-threshold-blocks", 1.2, 0.1, 16.0);
        double yawThreshold = doubleSetting(blocks, b, "yaw-threshold-degrees", 6.0, 0.1, 120.0);
        double pitchThreshold = doubleSetting(blocks, b, "pitch-threshold-degrees", 4.0, 0.1, 120.0);
        int maxSteps = intSetting(blocks, b, "max-steps-per-scan", DEFAULT_MAX_STEPS, 10_000, 1_000_000);
        int targetRays = intSetting(blocks, b, "target-total-rays", DEFAULT_TARGET_RAYS, 500, 10_000);
        int maxRevealed = intSetting(blocks, b, "max-revealed-blocks-per-scan", DEFAULT_MAX_REVEALED, 4_096, 262_144);
        int scanMicros = intSetting(blocks, b, "max-scan-micros", (int) DEFAULT_SCAN_MICROS, 200, 10_000);
        int scanMicrosPerTick = intSetting(blocks, b, "max-scan-micros-per-tick", (int) DEFAULT_SCAN_MICROS_PER_TICK, 1_000, 40_000);
        int extraViewChunks = intSetting(blocks, b, "extra-view-chunks", 1, 0, 4);

        int entitySize = intSetting(entities, e, "size", DEFAULT_ENTITY_GRID_SIZE, MIN_GRID_SIZE, MAX_ENTITY_GRID_SIZE);
        int entityScanTicks = intSetting(entities, e, "scan-ticks", 2, 1, 20);
        double scanRadius = doubleSetting(entities, e, "scan-radius-blocks", 128.0, 8.0, 200.0);
        int occlusion = intSetting(entities, e, "occlusion-blocks", 1, 1, 8);
        int entityMicros = intSetting(entities, e, "max-scan-micros", (int) DEFAULT_ENTITY_SCAN_MICROS, 100, 10_000);
        int entityMicrosPerTick = intSetting(entities, e, "max-scan-micros-per-tick", (int) DEFAULT_ENTITY_SCAN_MICROS_PER_TICK, 1_000, 40_000);

        GridSettings.BlockGrid blockGrid = new GridSettings.BlockGrid(blockSize, grace, blockScanTicks, moveThreshold, yawThreshold, pitchThreshold, maxSteps, targetRays, maxRevealed, scanMicros, scanMicrosPerTick, extraViewChunks);
        GridSettings.EntityGrid entityGrid = new GridSettings.EntityGrid(entitySize, entityScanTicks, scanRadius, occlusion, entityMicros, entityMicrosPerTick);
        return new GridSettings(blockGrid, entityGrid);
    }

    // The file's own value of a key, or null when it is missing.
    private static Object rawValue(YamlSection section, String key) {
        return section == null ? null : section.get(key);
    }

    // A whole-number setting. A wrong or out-of-range value is logged, never replaced silently.
    private int intSetting(YamlSection section, String path, String key, int defaultValue, int min, int max) {
        Object raw = rawValue(section, key);
        if (raw == null) {
            return defaultValue;
        }
        double value;
        if (raw instanceof Number number) {
            value = number.doubleValue();
        } else {
            try {
                value = Double.parseDouble(raw.toString().trim());
            } catch (NumberFormatException exception) {
                Log.warning(path + key + ": '" + raw + "' is not a number; using " + defaultValue + ".");
                return defaultValue;
            }
        }
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            Log.warning(path + key + ": '" + raw + "' is not a number; using " + defaultValue + ".");
            return defaultValue;
        }
        if (value != Math.rint(value)) {
            Log.warning(path + key + ": " + raw + " must be a whole number; using " + Math.round(value) + ".");
        }
        long rounded = Math.round(value);
        if (rounded < min || rounded > max) {
            long clamped = Math.max(min, Math.min(max, rounded));
            Log.warning(path + key + ": " + raw + " is outside " + min + " to " + max + "; using " + clamped + ".");
            return (int) clamped;
        }
        return (int) rounded;
    }

    // A decimal setting, reported like intSetting.
    private double doubleSetting(YamlSection section, String path, String key, double defaultValue, double min, double max) {
        Object raw = rawValue(section, key);
        if (raw == null) {
            return defaultValue;
        }
        double value;
        if (raw instanceof Number number) {
            value = number.doubleValue();
        } else {
            try {
                value = Double.parseDouble(raw.toString().trim());
            } catch (NumberFormatException exception) {
                Log.warning(path + key + ": '" + raw + "' is not a number; using " + defaultValue + ".");
                return defaultValue;
            }
        }
        if (Double.isNaN(value) || value < min || value > max) {
            double clamped = Double.isNaN(value) ? defaultValue : Math.max(min, Math.min(max, value));
            Log.warning(path + key + ": " + raw + " is outside " + min + " to " + max + "; using " + clamped + ".");
            return clamped;
        }
        return value;
    }

    // A true/false setting, reported like intSetting.
    private boolean booleanSetting(YamlSection section, String path, String key, boolean defaultValue) {
        Object raw = rawValue(section, key);
        if (raw == null) {
            return defaultValue;
        }
        if (raw instanceof Boolean value) {
            return value;
        }
        String text = raw.toString().trim();
        if (text.equalsIgnoreCase("true") || text.equalsIgnoreCase("false")) {
            return Boolean.parseBoolean(text);
        }
        Log.warning(path + key + ": '" + raw + "' is not true or false; using " + defaultValue + ".");
        return defaultValue;
    }

    public WorldSettings worldSettings(GameWorld world) {
        return settingsIn(worlds, world);
    }

    // The settings of a world by name (its dimension id or the Paper-style folder name).
    public WorldSettings worldSettings(String worldName) {
        return worlds.getOrDefault(worldName, DISABLED);
    }

    public Map<String, WorldSettings> worldsSnapshot() {
        return worlds;
    }

    // A world's settings in a snapshot: under its dimension id first, then under the names a Paper server gives it.
    public static WorldSettings settingsIn(Map<String, WorldSettings> snapshot, GameWorld world) {
        if (world == null) {
            return DISABLED;
        }
        for (String name : world.configNames()) {
            WorldSettings settings = snapshot.get(name);
            if (settings != null) {
                return settings;
            }
        }
        return DISABLED;
    }

    public boolean hideEffects() {
        return hideEffects;
    }

    // Whether the locator bar may only show a direction for entities the viewer cannot see.
    public boolean hideLocatorPositions() {
        return hideLocatorPositions;
    }

    // Whether the start-up update check makes a request to the published version file.
    public boolean checkForUpdate() {
        return checkForUpdate;
    }

    public double farSoundDistance() {
        return farSoundDistance;
    }

    public String[] importantSounds() {
        return importantSounds;
    }

    // The grids section of the last applied file, or null when it had none.
    public YamlSection gridsSection() {
        return gridsSection;
    }

    public GridSettings.BlockGrid blockGrid() {
        return grids.blocks();
    }

    public GridSettings.EntityGrid entityGrid() {
        return grids.entities();
    }

    // The worlds the protection is on for, by the names the file lists them under, in that order.
    public List<String> protectedWorlds() {
        List<String> names = new ArrayList<>();
        for (Map.Entry<String, WorldSettings> entry : worlds.entrySet()) {
            if (entry.getValue().enabled()) {
                names.add(entry.getKey());
            }
        }
        return names;
    }
}
