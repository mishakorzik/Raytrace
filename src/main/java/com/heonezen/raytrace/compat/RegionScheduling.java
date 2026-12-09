package com.heonezen.raytrace.compat;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.plugin.Plugin;

// The region schedulers (Paper 1.20+, Folia). Created by name only where the server has them.
final class RegionScheduling implements Scheduling.Backend {

    @Override
    public void runFor(Plugin plugin, Entity entity, Runnable task) {
        entity.getScheduler().run(plugin, ignored -> task.run(), null);
    }

    @Override
    public Scheduling.Task repeatFor(Plugin plugin, Entity entity, Runnable task, Runnable retired, long delay, long period) {
        ScheduledTask scheduled = entity.getScheduler().runAtFixedRate(plugin, ignored -> task.run(), retired, delay, period);
        return scheduled == null ? null : scheduled::cancel;
    }

    @Override
    public void runLater(Plugin plugin, Runnable task, long delay) {
        Bukkit.getGlobalRegionScheduler().runDelayed(plugin, ignored -> task.run(), delay);
    }

    @Override
    public void runAt(Plugin plugin, Location location, Runnable task) {
        Bukkit.getRegionScheduler().run(plugin, location, ignored -> task.run());
    }

    @Override
    public void runAsync(Plugin plugin, Runnable task) {
        Bukkit.getAsyncScheduler().runNow(plugin, ignored -> task.run());
    }

    @Override
    public boolean owns(Entity entity) {
        return Bukkit.isOwnedByCurrentRegion(entity);
    }

    @Override
    public boolean ownsChunk(World world, int chunkX, int chunkZ) {
        try {
            return Bukkit.isOwnedByCurrentRegion(world, chunkX, chunkZ);
        } catch (ClassCastException notAServerWorld) {
            // A made-up world (the self-check's) has no regions: its own reads are always allowed.
            return true;
        }
    }
}
