package com.heonezen.raytrace.protocol;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class NativeProtocolTest {

    // Shaped like the server's packets: private final fields, a superclass field, getters.
    static class Base {
        private final int inherited;

        Base(int inherited) {
            this.inherited = inherited;
        }
    }

    static final class FakePacket extends Base {
        private final int id;
        private final double x;
        private final byte[] buffer;
        private final List<Object> blockEntitiesData;

        FakePacket(int id, double x, byte[] buffer, List<Object> blockEntitiesData) {
            super(99);
            this.id = id;
            this.x = x;
            this.buffer = buffer;
            this.blockEntitiesData = blockEntitiesData;
        }

        public double getX() {
            return x;
        }
    }

    static final class NoIdPacket {
        private final String name = "none";
    }

    @Test
    void readsEntityIdsUnboxed() {
        assertEquals(42, NativeProtocol.readEntityId(new FakePacket(42, 0, null, null), "entityId", "id"));
        assertEquals(NativeProtocol.NO_ENTITY_ID, NativeProtocol.readEntityId(new NoIdPacket(), "id", "entityId"));
    }

    @Test
    void readsNumbersFromGettersAndFields() {
        FakePacket packet = new FakePacket(1, 2.5, null, null);
        assertEquals(2.5, NativeProtocol.readNumber(packet, "getX").doubleValue());
        assertEquals(1, NativeProtocol.readNumber(packet, "missing", "id").intValue());
        assertNull(NativeProtocol.readNumber(packet, "missing"));
    }

    @Test
    void readsAndWritesPrivateFinalFieldsIncludingInheritedOnes() {
        FakePacket packet = new FakePacket(1, 0, new byte[]{1}, null);
        assertEquals(99, NativeProtocol.get(packet, "inherited"));
        NativeProtocol.set(packet, "buffer", new byte[]{7});
        assertArrayEquals(new byte[]{7}, (byte[]) NativeProtocol.get(packet, "buffer"));
        assertThrows(IllegalStateException.class, () -> NativeProtocol.get(packet, "nope"));
        assertThrows(IllegalStateException.class, () -> NativeProtocol.get(packet, "nope"), "a cached miss still throws");
    }

    @Test
    void firstNonNullField() {
        FakePacket packet = new FakePacket(1, 0, null, List.of("a"));
        assertEquals(List.of("a"), NativeProtocol.readFirstField(packet, "buffer", "blockEntitiesData"));
        assertNull(NativeProtocol.readFirstField(packet, "buffer", "missing"));
    }

    @Test
    void copyWithLeavesTheSharedOriginalUntouched() {
        byte[] buffer = {1, 2, 3};
        List<Object> entities = List.of("chest");
        FakePacket original = new FakePacket(5, 1.0, buffer, entities);
        FakePacket copy = (FakePacket) NativeProtocol.copyWith(FakePacket.class, original, new String[]{"buffer"}, new Object[]{new byte[]{9}});
        assertNotSame(original, copy);
        assertEquals(5, NativeProtocol.readEntityId(copy, "id"));
        assertEquals(99, NativeProtocol.get(copy, "inherited"));
        assertSame(entities, NativeProtocol.get(copy, "blockEntitiesData"));
        assertArrayEquals(new byte[]{9}, (byte[]) NativeProtocol.get(copy, "buffer"));
        assertSame(buffer, NativeProtocol.get(original, "buffer"), "the original keeps its own data");
    }

    @Test
    void copyWithBuildsAPacketFromNothing() {
        FakePacket made = (FakePacket) NativeProtocol.copyWith(FakePacket.class, null, new String[]{"id", "x"}, new Object[]{7, 2.5});
        assertEquals(7, NativeProtocol.readEntityId(made, "id"));
        assertEquals(2.5, made.getX());
        assertNull(NativeProtocol.get(made, "buffer"));
    }
    static final class Numbers {
        private final int primitive = -98_765;
        private final Integer boxed = 1_234_567;
    }

    static final class IdList {
        private final int[] ids;

        IdList(int... ids) {
            this.ids = ids;
        }

        public int[] toIntArray() {
            return ids.clone();
        }
    }

    static final class BeanRemovePacket {
        private final IdList ids = new IdList(3, 4);

        public IdList getEntityIds() {
            return ids;
        }
    }

    static final class RecordStyleRemovePacket {
        private final IdList ids = new IdList(5);

        public IdList entityIds() {
            return ids;
        }
    }

    @Test
    void readsIntFieldsUnboxedAndBoxedOnes() {
        assertEquals(-98_765, NativeProtocol.getInt(new Numbers(), "primitive"));
        assertEquals(1_234_567, NativeProtocol.getInt(new Numbers(), "boxed"));
        assertThrows(IllegalStateException.class, () -> NativeProtocol.getInt(new Numbers(), "missing"));
    }

    @Test
    void readsRemovedEntityIdsThroughEitherAccessor() {
        assertArrayEquals(new int[]{3, 4}, NativeProtocol.removeEntityIds(new BeanRemovePacket()));
        assertArrayEquals(new int[]{5}, NativeProtocol.removeEntityIds(new RecordStyleRemovePacket()));
        assertThrows(IllegalStateException.class, () -> NativeProtocol.removeEntityIds(new NoIdPacket()));
    }

    @Test
    void withFieldReturnsAPrivateCopyAndKeepsTheSharedOriginal() {
        FakePacket original = new FakePacket(5, 1.0, new byte[]{1}, List.of("a"));
        Object copy = NativeProtocol.withField(original, "blockEntitiesData", List.of("b"));
        assertNotSame(original, copy);
        assertEquals(List.of("b"), NativeProtocol.get(copy, "blockEntitiesData"));
        assertEquals(List.of("a"), NativeProtocol.get(original, "blockEntitiesData"));
        assertEquals(5, NativeProtocol.readEntityId(copy, "id"));
    }

    // Shaped like the newest game versions' record packets (26.x makes the chunk packet a record).
    record RecordPacket(int x, int z, Object chunkData, Object lightData) {}

    @Test
    void recordsAreRebuiltThroughTheirCanonicalConstructor() {
        RecordPacket original = new RecordPacket(3, -4, "data", "light");
        Object copy = NativeProtocol.withField(original, "chunkData", "masked");
        assertNotSame(original, copy);
        assertEquals(new RecordPacket(3, -4, "masked", "light"), copy);
        assertEquals("data", original.chunkData(), "the original keeps its own data");
        assertNull(NativeProtocol.copyWith(RecordPacket.class, original, new String[]{"missing"}, new Object[]{1}), "an unknown component gives no copy");
    }
}