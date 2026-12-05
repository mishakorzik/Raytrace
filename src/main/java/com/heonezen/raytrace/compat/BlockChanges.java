package com.heonezen.raytrace.compat;

import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;

import java.util.List;
import java.util.function.BiConsumer;

// Sends block changes through the Bukkit API (only the slow fallback path uses this).
public final class BlockChanges {

    // One block change.
    public record Change(int x, int y, int z, BlockData data) {}

    // Paper's batched Position API (1.19.3+), loaded by name; null on older servers.
    private static final BiConsumer<Player, List<Change>> BATCHED = batched();

    private BlockChanges() {}

    @SuppressWarnings("unchecked")
    private static BiConsumer<Player, List<Change>> batched() {
        try {
            Class.forName("io.papermc.paper.math.Position");
            return (BiConsumer<Player, List<Change>>) Class.forName("com.heonezen.raytrace.compat.PositionChanges").getDeclaredConstructor().newInstance();
        } catch (ReflectiveOperationException | LinkageError exception) {
            return null;
        }
    }

    // One packet per call where the server can batch, one per block otherwise.
    public static void send(Player player, World world, List<Change> changes) {
        if (changes.isEmpty()) {
            return;
        }
        if (BATCHED != null) {
            BATCHED.accept(player, changes);
            return;
        }
        for (Change change : changes) {
            player.sendBlockChange(new Location(world, change.x(), change.y(), change.z()), change.data());
        }
    }
}
