package com.heonezen.raytrace.compat;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;

// Task scheduling on every supported server: the region schedulers where the server has them (Paper 1.20+, Folia),
// the classic Bukkit scheduler otherwise. RegionScheduling is loaded by name, so older servers never see its API.
public final class Scheduling {

    // A scheduled task that can be cancelled.
    public interface Task {
        void cancel();
    }

    // What both schedulers offer.
    interface Backend {
        void runFor(Plugin plugin, Entity entity, Runnable task);

        Task repeatFor(Plugin plugin, Entity entity, Runnable task, Runnable retired, long delay, long period);

        void runLater(Plugin plugin, Runnable task, long delay);

        void runAt(Plugin plugin, Location location, Runnable task);

        void runAsync(Plugin plugin, Runnable task);

        boolean owns(Entity entity);

        boolean ownsChunk(World world, int chunkX, int chunkZ);
    }

    private static final Backend BACKEND = select();

    private Scheduling() {}

    private static Backend select() {
        try {
            Class.forName("io.papermc.paper.threadedregions.scheduler.ScheduledTask");
            // The scheduler classes came before some of the calls used here, so every call is checked up front.
            Entity.class.getMethod("getScheduler");
            Bukkit.class.getMethod("getGlobalRegionScheduler");
            Bukkit.class.getMethod("getRegionScheduler");
            Bukkit.class.getMethod("getAsyncScheduler");
            Bukkit.class.getMethod("isOwnedByCurrentRegion", Entity.class);
            Bukkit.class.getMethod("isOwnedByCurrentRegion", World.class, int.class, int.class);
            return (Backend) Class.forName("com.heonezen.raytrace.compat.RegionScheduling").getDeclaredConstructor().newInstance();
        } catch (ReflectiveOperationException | LinkageError exception) {
            return new BukkitBackend();
        }
    }

    // Runs once on the thread that owns this entity.
    public static void runFor(Plugin plugin, Entity entity, Runnable task) {
        BACKEND.runFor(plugin, entity, task);
    }

    // Repeats on the thread that owns this entity; 'retired' runs once when the entity is gone (a player leaving).
    public static Task repeatFor(Plugin plugin, Entity entity, Runnable task, Runnable retired, long delay, long period) {
        return BACKEND.repeatFor(plugin, entity, task, retired, delay, period);
    }

    // Runs once, later, on the global thread (the main thread before Folia).
    public static void runLater(Plugin plugin, Runnable task, long delay) {
        BACKEND.runLater(plugin, task, delay);
    }

    // Runs once on the thread that owns this location.
    public static void runAt(Plugin plugin, Location location, Runnable task) {
        BACKEND.runAt(plugin, location, task);
    }

    // Runs once off the server threads.
    public static void runAsync(Plugin plugin, Runnable task) {
        BACKEND.runAsync(plugin, task);
    }

    // Whether the current thread may touch this entity.
    public static boolean owns(Entity entity) {
        return BACKEND.owns(entity);
    }

    // Whether the current thread may read this chunk through the Bukkit API (on Folia only its own region's chunks).
    public static boolean ownsChunk(World world, int chunkX, int chunkZ) {
        return BACKEND.ownsChunk(world, chunkX, chunkZ);
    }

    // The classic scheduler: everything on the main thread.
    private static final class BukkitBackend implements Backend {
        @Override
        public void runFor(Plugin plugin, Entity entity, Runnable task) {
            Bukkit.getScheduler().runTask(plugin, task);
        }

        @Override
        public Task repeatFor(Plugin plugin, Entity entity, Runnable task, Runnable retired, long delay, long period) {
            BukkitTask[] holder = new BukkitTask[1];
            holder[0] = Bukkit.getScheduler().runTaskTimer(plugin, () -> {
                // A dead player is not "valid" but still online, so players are judged by isOnline.
                boolean present = entity instanceof Player player ? player.isOnline() : entity.isValid();
                if (present) {
                    task.run();
                } else {
                    holder[0].cancel();
                    retired.run();
                }
            }, delay, period);
            return holder[0]::cancel;
        }

        @Override
        public void runLater(Plugin plugin, Runnable task, long delay) {
            Bukkit.getScheduler().runTaskLater(plugin, task, delay);
        }

        @Override
        public void runAt(Plugin plugin, Location location, Runnable task) {
            Bukkit.getScheduler().runTask(plugin, task);
        }

        @Override
        public void runAsync(Plugin plugin, Runnable task) {
            Bukkit.getScheduler().runTaskAsynchronously(plugin, task);
        }

        @Override
        public boolean owns(Entity entity) {
            return Bukkit.isPrimaryThread();
        }

        @Override
        public boolean ownsChunk(World world, int chunkX, int chunkZ) {
            return Bukkit.isPrimaryThread();
        }
    }
}
