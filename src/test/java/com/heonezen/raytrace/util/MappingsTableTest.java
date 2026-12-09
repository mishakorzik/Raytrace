package com.heonezen.raytrace.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

// The bundled name table, read for every version it lists: the names the mod relies on must be there, with the right answer per version.
class MappingsTableTest {

    private static InputStream bundled() {
        return Objects.requireNonNull(MappingsTableTest.class.getClassLoader().getResourceAsStream("raytrace/names.gz"), "raytrace/names.gz is missing");
    }

    static List<String> versions() throws Exception {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(new GZIPInputStream(bundled()), StandardCharsets.UTF_8))) {
            String header = reader.readLine();
            return List.of(header.substring("raytrace-names 1 ".length()).split(" "));
        }
    }

    private static Mappings.Table table(String version) throws Exception {
        try (InputStream stream = bundled()) {
            return Mappings.read(stream, version);
        }
    }

    private static String method(Mappings.Table table, String owner, String name, String params, int count) {
        return table.method(List.of(owner), "#" + name + params, "#" + name + "/" + count);
    }

    @Test
    void everyObfuscatedVersionFrom118To12111IsListed() throws Exception {
        List<String> versions = versions();
        assertEquals("1.18", versions.get(0));
        assertEquals("1.21.11", versions.get(versions.size() - 1));
        assertEquals(27, versions.size());
    }

    @ParameterizedTest(name = "Minecraft {0}")
    @MethodSource("versions")
    void theNamesTheModUsesAreThere(String version) throws Exception {
        Mappings.Table table = table(version);
        assertNotNull(table, version);
        assertTrue(table.known, version);
        assertTrue(table.classes.size() > 1400, "only " + table.classes.size() + " classes for " + version);
        // Intermediary names never change between versions.
        assertEquals("net.minecraft.class_3218", table.classes.get("net.minecraft.server.level.ServerLevel"));
        assertEquals("net.minecraft.class_3222", table.classes.get("net.minecraft.server.level.ServerPlayer"));
        assertEquals("net.minecraft.server.level.ServerPlayer", table.classesBack.get("net.minecraft.class_3222"));
        for (String mojang : new String[]{
                "net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket",
                "net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket",
                "net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket",
                "net.minecraft.network.protocol.game.ClientboundAddEntityPacket",
                "net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket",
                "net.minecraft.world.level.chunk.LevelChunkSection",
                "net.minecraft.world.level.chunk.PalettedContainer",
                "net.minecraft.server.level.ChunkMap$TrackedEntity",
                "net.minecraft.server.level.ChunkHolder",
                "net.minecraft.world.entity.decoration.ArmorStand"}) {
            assertNotNull(table.classes.get(mojang), mojang + " is missing for " + version);
        }
        assertTrue(table.classes.containsKey("net.minecraft.world.entity.monster.Zombie") || table.classes.containsKey("net.minecraft.world.entity.monster.zombie.Zombie"), "no zombie class for " + version);
        assertNotNull(table.fields.get("net.minecraft.server.level.ChunkMap#visibleChunkMap"), version);
        assertNotNull(table.fields.get("net.minecraft.server.level.ChunkMap#entityMap"), version);
        assertNotNull(table.fields.get("net.minecraft.server.level.ChunkHolder#fullChunkFuture"), version);
        assertNotNull(table.fields.get("net.minecraft.server.network.ServerGamePacketListenerImpl#player"), version);
        assertNotNull(table.fields.get("net.minecraft.server.network.ServerGamePacketListenerImpl#awaitingTeleport"), version);
        assertNotNull(table.fields.get("net.minecraft.network.Connection#channel"), version);
        assertNotNull(table.fields.get("net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData#buffer"), version);
        assertNotNull(table.fields.get("net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket#states"), version);
        assertNotNull(method(table, "net.minecraft.world.level.chunk.LevelChunkSection", "getBlockState", "(III)", 3), version);
        assertNotNull(method(table, "net.minecraft.world.level.chunk.LevelChunkSection", "hasOnlyAir", "()", 0), version);
        assertNotNull(method(table, "net.minecraft.world.level.chunk.ChunkAccess", "getSections", "()", 0), version);
        assertNotNull(method(table, "net.minecraft.world.level.LevelHeightAccessor", "getSectionIndex", "(I)", 1), version);
        assertNotNull(method(table, "net.minecraft.world.level.block.state.BlockBehaviour$BlockStateBase", "canOcclude", "()", 0), version);
        assertNotNull(method(table, "net.minecraft.server.level.ChunkMap$TrackedEntity", "removePlayer", "(Lnet/minecraft/server/level/ServerPlayer;)", 1), version);
        assertNotNull(method(table, "net.minecraft.server.level.ChunkMap$TrackedEntity", "updatePlayer", "(Lnet/minecraft/server/level/ServerPlayer;)", 1), version);
        assertNotNull(method(table, "net.minecraft.world.entity.Entity", "getEyeY", "()", 0), version);
    }

    @Test
    void namesThatChangedBetweenVersionsAnswerPerVersion() throws Exception {
        String minY = "net.minecraft.world.level.LevelHeightAccessor";
        assertNotNull(method(table("1.21.1"), minY, "getMinBuildHeight", "()", 0));
        assertNull(method(table("1.21.1"), minY, "getMinY", "()", 0));
        assertNull(method(table("1.21.2"), minY, "getMinBuildHeight", "()", 0));
        assertNotNull(method(table("1.21.2"), minY, "getMinY", "()", 0));
        // ChunkHolder#getFullChunk existed from 1.18.2 to 1.20.4 only.
        String holder = "net.minecraft.server.level.ChunkHolder";
        assertNull(method(table("1.18.1"), holder, "getFullChunk", "()", 0));
        assertNotNull(method(table("1.20.1"), holder, "getFullChunk", "()", 0));
        assertNull(method(table("1.20.5"), holder, "getFullChunk", "()", 0));
        // The game listener's connection moved to its new common superclass in 1.20.2.
        assertNotNull(table("1.20.1").fields.get("net.minecraft.server.network.ServerGamePacketListenerImpl#connection"));
        assertNull(table("1.20.2").fields.get("net.minecraft.server.network.ServerGamePacketListenerImpl#connection"));
        assertNotNull(table("1.20.2").fields.get("net.minecraft.server.network.ServerCommonPacketListenerImpl#connection"));
        // The 1.18 spawn packets for mobs and paintings.
        assertNotNull(table("1.18.2").classes.get("net.minecraft.network.protocol.game.ClientboundAddMobPacket"));
        assertNull(table("1.19").classes.get("net.minecraft.network.protocol.game.ClientboundAddMobPacket"));
    }

    @Test
    void inheritedMembersAreFoundWhereTheyAreDeclared() throws Exception {
        // CommandSourceStack#hasPermission(int) is declared by an interface: SharedSuggestionProvider up to 1.21.5, PermissionSource
        // from 1.21.6 to 1.21.10. The table keeps every ancestor of the classes it keeps, so the lookup finds it either way.
        for (String version : new String[]{"1.18", "1.20.1", "1.21.5", "1.21.6", "1.21.8", "1.21.10"}) {
            Mappings.Table table = table(version);
            List<String> hierarchy = new java.util.ArrayList<>(List.of("net.minecraft.commands.CommandSourceStack", "net.minecraft.commands.SharedSuggestionProvider"));
            if (table.classes.containsKey("net.minecraft.commands.PermissionSource")) {
                hierarchy.add("net.minecraft.commands.PermissionSource");
            }
            assertNotNull(table.method(hierarchy, "#hasPermission(I)", "#hasPermission/1"), "hasPermission(int) for " + version);
        }
        assertTrue(table("1.21.8").classes.containsKey("net.minecraft.commands.PermissionSource"));
        // Every kept class brings its superclasses: ServerPlayer up to Entity.
        Mappings.Table table = table("1.20.1");
        for (String ancestor : new String[]{"net.minecraft.world.entity.player.Player", "net.minecraft.world.entity.LivingEntity", "net.minecraft.world.entity.Entity"}) {
            assertNotNull(table.classes.get(ancestor), ancestor);
        }
    }

    @Test
    void anUnknownVersionTakesTheNewestNames() throws Exception {
        Mappings.Table table = table("25w99a");
        assertNotNull(table);
        assertFalse(table.known);
        String minY = "net.minecraft.world.level.LevelHeightAccessor";
        assertEquals(method(table("1.21.11"), minY, "getMinY", "()", 0), method(table, minY, "getMinY", "()", 0));
        assertEquals(table("1.21.11").classes.get("net.minecraft.server.level.ServerLevel"), table.classes.get("net.minecraft.server.level.ServerLevel"));
    }

    @Test
    void aBrokenTableIsRefused() throws Exception {
        assertNull(Mappings.Table.parse(new BufferedReader(new java.io.StringReader("something else\n")), "1.20.1"));
        assertNull(Mappings.Table.parse(new BufferedReader(new java.io.StringReader("")), "1.20.1"));
    }
}
