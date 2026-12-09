package com.heonezen.raytrace.engine;

import com.heonezen.raytrace.util.EntityKind;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Arrow;
import org.bukkit.entity.Boat;
import org.bukkit.entity.ExperienceOrb;
import org.bukkit.entity.FallingBlock;
import org.bukkit.entity.Horse;
import org.bukkit.entity.Item;
import org.bukkit.entity.ItemFrame;
import org.bukkit.entity.LightningStrike;
import org.bukkit.entity.Llama;
import org.bukkit.entity.Minecart;
import org.bukkit.entity.Painting;
import org.bukkit.entity.Pig;
import org.bukkit.entity.Player;
import org.bukkit.entity.Snowball;
import org.bukkit.entity.Strider;
import org.bukkit.entity.TNTPrimed;
import org.bukkit.entity.Zombie;
import org.bukkit.entity.minecart.HopperMinecart;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BukkitKindsTest {

    @SuppressWarnings("unchecked")
    private static EntityKind kindOf(Class<?> type) throws ReflectiveOperationException {
        Field field = RaytraceEngine.class.getDeclaredField("BUKKIT_KINDS");
        field.setAccessible(true);
        return ((ClassValue<EntityKind>) field.get(null)).get(type);
    }

    @Test
    void rideableAnimalsAreMobsLikeTheServerClassesSay() throws ReflectiveOperationException {
        assertEquals(EntityKind.MOB, kindOf(Horse.class));
        assertEquals(EntityKind.MOB, kindOf(Llama.class));
        assertEquals(EntityKind.MOB, kindOf(Pig.class));
        assertEquals(EntityKind.MOB, kindOf(Strider.class));
        assertEquals(EntityKind.MOB, kindOf(Zombie.class));
    }

    @Test
    void everyOtherKindKeepsItsCategory() throws ReflectiveOperationException {
        assertEquals(EntityKind.VEHICLE, kindOf(Minecart.class));
        assertEquals(EntityKind.VEHICLE, kindOf(HopperMinecart.class));
        assertEquals(EntityKind.VEHICLE, kindOf(Boat.class));
        assertEquals(EntityKind.DECOR, kindOf(ArmorStand.class));
        assertEquals(EntityKind.DECOR, kindOf(ItemFrame.class));
        assertEquals(EntityKind.DECOR, kindOf(Painting.class));
        assertEquals(EntityKind.PLAYER, kindOf(Player.class));
        assertEquals(EntityKind.ITEM, kindOf(Item.class));
        assertEquals(EntityKind.ITEM, kindOf(ExperienceOrb.class));
        assertEquals(EntityKind.PROJECTILE, kindOf(Arrow.class));
        assertEquals(EntityKind.PROJECTILE, kindOf(Snowball.class));
        assertEquals(EntityKind.MISC, kindOf(TNTPrimed.class));
        assertEquals(EntityKind.MISC, kindOf(FallingBlock.class));
        assertEquals(EntityKind.OTHER, kindOf(LightningStrike.class));
    }
}
