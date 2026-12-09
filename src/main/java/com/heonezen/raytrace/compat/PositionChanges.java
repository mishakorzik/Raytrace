package com.heonezen.raytrace.compat;

import io.papermc.paper.math.Position;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

// Batched block changes through Paper's Position API (1.19.3+). Created by name only where it exists.
final class PositionChanges implements BiConsumer<Player, List<BlockChanges.Change>> {

    @Override
    public void accept(Player player, List<BlockChanges.Change> changes) {
        Map<Position, BlockData> blocks = new HashMap<>();
        for (BlockChanges.Change change : changes) {
            blocks.put(Position.block(change.x(), change.y(), change.z()), change.data());
        }
        player.sendMultiBlockChange(blocks);
    }
}
