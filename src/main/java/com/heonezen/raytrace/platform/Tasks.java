package com.heonezen.raytrace.platform;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

// Delayed tasks on the server's main thread (run at the start of a server tick) and work off the server threads.
public final class Tasks {

    private record Delayed(long dueTick, Runnable task) {}

    private static final List<Delayed> DELAYED = new ArrayList<>();
    private static long tick;
    // One daemon thread for the off-thread self-check; it ends after a while without work.
    private static final ExecutorService ASYNC = asyncExecutor();

    private Tasks() {}

    private static ExecutorService asyncExecutor() {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(0, 1, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), runnable -> {
            Thread thread = new Thread(runnable, "Raytrace worker");
            thread.setDaemon(true);
            thread.setPriority(Thread.NORM_PRIORITY - 1);
            return thread;
        });
        return executor;
    }

    // Runs on the main thread after this many ticks (at least one).
    public static synchronized void runLater(Runnable task, long delayTicks) {
        DELAYED.add(new Delayed(tick + Math.max(1L, delayTicks), task));
    }

    // Runs off the server threads.
    public static void runAsync(Runnable task) {
        ASYNC.execute(() -> {
            try {
                task.run();
            } catch (Throwable throwable) {
                Log.warning("A Raytrace background task failed", throwable);
            }
        });
    }

    // Called once per server tick on the main thread: runs what is due.
    public static void tick() {
        List<Runnable> due = null;
        synchronized (Tasks.class) {
            tick++;
            if (DELAYED.isEmpty()) {
                return;
            }
            for (int i = DELAYED.size() - 1; i >= 0; i--) {
                Delayed delayed = DELAYED.get(i);
                if (delayed.dueTick() <= tick) {
                    if (due == null) {
                        due = new ArrayList<>();
                    }
                    due.add(delayed.task());
                    DELAYED.remove(i);
                }
            }
        }
        if (due == null) {
            return;
        }
        // Oldest first: they were collected from the end.
        for (int i = due.size() - 1; i >= 0; i--) {
            try {
                due.get(i).run();
            } catch (Throwable throwable) {
                Log.warning("A delayed Raytrace task failed", throwable);
            }
        }
    }

    // Forgets every pending task (server stop).
    public static synchronized void clear() {
        DELAYED.clear();
    }
}
