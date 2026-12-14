package com.heonezen.raytrace.config;

import com.heonezen.raytrace.TestSupport;
import com.heonezen.raytrace.platform.GameWorld;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RaytraceConfigTest {

    // The bundled config.yml.
    private static YamlSection bundled() {
        return Objects.requireNonNull(RaytraceConfig.bundledDefaults(), "the jar must carry raytrace/config.yml");
    }

    private static RaytraceConfig parse(List<String> messages, String yaml) {
        RaytraceConfig[] result = new RaytraceConfig[1];
        messages.addAll(TestSupport.logOf(() -> result[0] = new RaytraceConfig(YamlSection.parse(yaml))));
        return result[0];
    }

    @ParameterizedTest(name = "extra-view-chunks {0} -> {1}")
    @CsvSource({"0, 0", "1, 1", "4, 4", "9, 4", "-2, 0"})
    void extraViewChunksStaysBetweenZeroAndFour(int configured, int expected) {
        RaytraceConfig config = parse(new ArrayList<>(), "grids:\n  blocks:\n    extra-view-chunks: " + configured + "\n");
        assertEquals(expected, config.blockGrid().extraViewChunks());
    }

    @Test
    void notANumberAndInfinityFallBackToTheDefault() {
        List<String> messages = new ArrayList<>();
        RaytraceConfig config = parse(messages, "worlds:\n  world:\n    surface-buffer: .nan\ngrids:\n  blocks:\n    size: .inf\n");
        assertEquals(4, config.worldSettings("world").surfaceBuffer(), ".nan must not round to 0");
        assertEquals(8, config.blockGrid().size(), ".inf must not clamp to the maximum");
        assertEquals(2, messages.size(), "each one is reported: " + messages);
    }

    @Test
    void codeDefaultsMatchTheBundledFile() {
        List<String> messages = new ArrayList<>();
        RaytraceConfig[] fromFile = new RaytraceConfig[1];
        messages.addAll(TestSupport.logOf(() -> fromFile[0] = new RaytraceConfig(bundled())));
        RaytraceConfig fromDefaults = parse(messages, "worlds:\n  world: {}\n");
        assertEquals(fromFile[0].blockGrid(), fromDefaults.blockGrid(), "grids.blocks defaults drifted from config.yml");
        assertEquals(fromFile[0].entityGrid(), fromDefaults.entityGrid(), "grids.entities defaults drifted from config.yml");
        assertEquals(fromFile[0].hideEffects(), fromDefaults.hideEffects());
        assertEquals(fromFile[0].hideLocatorPositions(), fromDefaults.hideLocatorPositions());
        assertEquals(fromFile[0].farSoundDistance(), fromDefaults.farSoundDistance());
        assertEquals(fromFile[0].importantSounds().length, fromDefaults.importantSounds().length);
        assertTrue(messages.isEmpty(), "the bundled file must parse without warnings: " + messages);
    }

    @Test
    void worldDefaultsMatchTheBundledFile() {
        YamlSection world = bundled().getSection("worlds").getSection("minecraft:overworld");
        assertNotNull(world, "the bundled file lists the overworld by its dimension id");
        RaytraceConfig config = parse(new ArrayList<>(), "worlds:\n  world: {}\n");
        WorldSettings settings = config.worldSettings("world");
        assertEquals(world.get("enabled"), settings.enabled());
        assertEquals(world.get("surface-buffer"), settings.surfaceBuffer());
        assertEquals(world.get("hide-mobs"), settings.hideMobs());
        assertEquals(world.get("hide-players"), settings.hidePlayers());
        assertEquals(world.get("hide-items"), settings.hideItems());
        assertEquals(world.get("hide-projectiles"), settings.hideProjectiles());
        assertEquals(world.get("hide-misc"), settings.hideMisc());
    }

    @Test
    void theBundledFileProtectsTheThreeVanillaDimensions() {
        RaytraceConfig config = new RaytraceConfig(bundled());
        for (String id : new String[]{"minecraft:overworld", "minecraft:the_nether", "minecraft:the_end"}) {
            WorldSettings settings = config.worldSettings(GameWorld.virtual(id, -64, 320));
            assertTrue(settings.enabled(), id);
            assertTrue(settings.terrainMaskingEnabled(), id + " has fake layers");
        }
        assertEquals("minecraft:deepslate", config.worldSettings(GameWorld.virtual("minecraft:overworld", -64, 320)).fakeBlockFor(-10));
        assertEquals("minecraft:netherrack", config.worldSettings(GameWorld.virtual("minecraft:the_nether", 0, 256)).fakeBlockFor(10));
        assertFalse(config.worldSettings(GameWorld.virtual("mymod:dungeon", 0, 256)).enabled(), "unlisted dimensions stay off");
    }

    @Test
    void paperWorldNamesStillWork() {
        RaytraceConfig config = parse(new ArrayList<>(), "worlds:\n  world:\n    layers:\n      - below-y: 64\n        block: STONE\n  world_nether:\n    enabled: false\n  world_the_end: {}\n");
        assertTrue(config.worldSettings(GameWorld.virtual("minecraft:overworld", -64, 320)).terrainMaskingEnabled());
        assertEquals("minecraft:stone", config.worldSettings(GameWorld.virtual("minecraft:overworld", -64, 320)).fakeBlockFor(0));
        assertFalse(config.worldSettings(GameWorld.virtual("minecraft:the_nether", 0, 256)).enabled());
        assertTrue(config.worldSettings(GameWorld.virtual("minecraft:the_end", 0, 256)).enabled());
    }

    @Test
    void theDimensionIdWinsOverThePaperName() {
        RaytraceConfig config = parse(new ArrayList<>(), "worlds:\n  world:\n    enabled: false\n  \"minecraft:overworld\":\n    enabled: true\n");
        assertTrue(config.worldSettings(GameWorld.virtual("minecraft:overworld", -64, 320)).enabled());
    }

    @Test
    void blockNamesAreNormalised() {
        assertEquals("minecraft:stone", RaytraceConfig.blockId("STONE"));
        assertEquals("minecraft:deepslate", RaytraceConfig.blockId(" Deepslate "));
        assertEquals("create:zinc_ore", RaytraceConfig.blockId("create:zinc_ore"));
        assertEquals(null, RaytraceConfig.blockId("not a block"));
        assertEquals(null, RaytraceConfig.blockId("a:b:c"));
    }

    @Test
    void unknownBlocksAreReportedAndSkipped() {
        List<String> messages = TestSupport.logOf(() -> {
            RaytraceConfig config = new RaytraceConfig(YamlSection.parse("worlds:\n  world:\n    layers:\n      - below-y: 64\n        block: NOT_A_BLOCK\n      - below-y: 0\n        block: STONE\n"), id -> id.equals("minecraft:stone"));
            assertEquals(0, config.worldSettings("world").maskCeilingY(), "only the known block's band is kept");
        });
        assertTrue(messages.stream().anyMatch(message -> message.contains("NOT_A_BLOCK")), messages.toString());
    }

    @Test
    void badValuesAreReportedAndReplaced() {
        List<String> messages = new ArrayList<>();
        String yaml = "worlds:\n  world:\n    hide-mobs: maybe\n    surface-buffer: 500\ngrids:\n  blocks:\n    size: abc\n    target-total-rays: 99999\n    max-scan-micros: '1500'\n  entities:\n    size: 2.5\n    max-scan-micros-per-tick: 0\nfar-sound-distance: 500\n";
        RaytraceConfig config = parse(messages, yaml);
        assertEquals(8, config.blockGrid().size(), "an unreadable size falls back to the default");
        assertEquals(10_000, config.blockGrid().targetTotalRays());
        assertEquals(1_500, config.blockGrid().maxScanMicros(), "a number in quotes is still a number");
        assertEquals(3, config.entityGrid().size());
        assertEquals(1_000, config.entityGrid().maxScanMicrosPerTick());
        assertEquals(128.0, config.farSoundDistance());
        WorldSettings world = config.worldSettings("world");
        assertTrue(world.hideMobs());
        assertEquals(64, world.surfaceBuffer());
        assertEquals(7, messages.size(), "one console line per bad value: " + messages);
    }

    @Test
    void aListedWorldWithoutEnabledIsProtected() {
        RaytraceConfig config = parse(new ArrayList<>(), "worlds:\n  survival:\n    hide-mobs: true\n");
        assertTrue(config.worldSettings("survival").enabled());
        assertFalse(config.worldSettings("unlisted").enabled(), "unlisted worlds stay off");
    }

    @Test
    void missingWorldsSectionIsReported() {
        List<String> messages = new ArrayList<>();
        parse(messages, "grids:\n  blocks:\n    size: 8\n");
        assertTrue(messages.stream().anyMatch(message -> message.contains("protects no world")), messages.toString());
    }

    @Test
    void outOfRangeEdgesAreAccepted() {
        List<String> messages = new ArrayList<>();
        RaytraceConfig config = parse(messages, "worlds:\n  world: {}\ngrids:\n  blocks:\n    size: 16\n    max-scan-micros-per-tick: 40000\n");
        assertEquals(16, config.blockGrid().size());
        assertEquals(40_000, config.blockGrid().maxScanMicrosPerTick());
        assertTrue(messages.isEmpty(), messages.toString());
    }

    @Test
    void aMissingFileIsWrittenFromTheBundledOneAndABrokenReloadKeepsTheOldSettings() throws Exception {
        Path directory = Files.createTempDirectory("raytrace-config");
        Path file = directory.resolve("raytrace").resolve("config.yml");
        try {
            RaytraceConfig config = new RaytraceConfig(file);
            assertTrue(Files.exists(file), "the default config.yml was not written");
            assertTrue(config.worldSettings(GameWorld.virtual("minecraft:overworld", -64, 320)).enabled());
            Files.writeString(file, "worlds:\n  world:\n    hide-mobs: [unclosed\n");
            List<String> messages = TestSupport.logOf(() -> assertFalse(config.reload(), "a broken file must not be applied"));
            assertTrue(messages.stream().anyMatch(message -> message.contains("cannot be read")), messages.toString());
            assertTrue(config.worldSettings(GameWorld.virtual("minecraft:overworld", -64, 320)).enabled(), "the previous settings stay active");
        } finally {
            Files.deleteIfExists(file);
            Files.deleteIfExists(file.getParent());
            Files.deleteIfExists(directory);
        }
    }
}
