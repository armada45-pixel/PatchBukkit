package org.patchbukkit.bootstrap;

import java.util.logging.Level;
import java.util.logging.Logger;
import org.bukkit.craftbukkit.CraftServer;
import org.bukkit.craftbukkit.scheduler.CraftScheduler;

/**
 * Bridges CraftScheduler's heartbeat to Pumpkin's tick loop.
 *
 * <p>When Pumpkin executes a server tick, it fires {@code ServerTickStartEvent}, which
 * triggers {@link #heartbeat()}. That advances the scheduler tick and executes all pending
 * synchronous tasks on the main thread (worker thread).
 */
public final class SchedulerBridge {

    private static final Logger LOGGER = Logger.getLogger("PatchBukkit");
    private static java.util.concurrent.ScheduledExecutorService fallbackTicker;
    private static volatile boolean inPluginBootstrap = false;
    private static final java.util.concurrent.atomic.AtomicLong HEARTBEAT_COUNT = new java.util.concurrent.atomic.AtomicLong(0);
    private static final java.lang.reflect.Field TICK_COUNT_FIELD = resolveTickCountField();
    private static final java.lang.reflect.Method RUN_ALL_TASKS_METHOD = resolveRunAllTasksMethod();

    private SchedulerBridge() {}

    private static java.lang.reflect.Field resolveTickCountField() {
        try {
            java.lang.reflect.Field f = net.minecraft.server.MinecraftServer.class.getDeclaredField("tickCount");
            f.setAccessible(true);
            return f;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static java.lang.reflect.Method resolveRunAllTasksMethod() {
        try {
            java.lang.reflect.Method m = net.minecraft.util.thread.BlockableEventLoop.class.getDeclaredMethod("runAllTasks");
            m.setAccessible(true);
            return m;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static void setInPluginBootstrap(boolean value) {
        inPluginBootstrap = value;
    }

    public static synchronized void startFallbackTicker() {
        if (fallbackTicker != null && !fallbackTicker.isShutdown()) return;
        fallbackTicker = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "PatchBukkit-SchedulerFallbackTicker");
            t.setDaemon(true);
            return t;
        });
        fallbackTicker.scheduleAtFixedRate(SchedulerBridge::heartbeat, 50, 50, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    public static synchronized void stopFallbackTicker() {
        if (fallbackTicker != null) {
            fallbackTicker.shutdownNow();
            fallbackTicker = null;
        }
    }

    /**
     * Called when Pumpkin's native {@code ServerTickStartEvent} fires on the JVM worker thread.
     * Shuts down the fallback ticker (used only in standalone JUnit tests) so all scheduler
     * heartbeats run exclusively and deterministically on the worker thread.
     */
    public static void onServerTick() {
        lastTickNanos = System.nanoTime();
        startStallWatch();
        if (fallbackTicker != null) {
            synchronized (SchedulerBridge.class) {
                if (fallbackTicker != null) {
                    fallbackTicker.shutdownNow();
                    fallbackTicker = null;
                }
            }
        }
        heartbeat();
    }

    private static final long STALL_NANOS = 3_000_000_000L;
    private static volatile long lastTickNanos;
    private static Thread stallWatch;

    /** Pumpkin only reports a slow tick after it ended: this logs where the Java threads are while it is stuck. */
    private static synchronized void startStallWatch() {
        if (stallWatch != null) return;
        stallWatch = new Thread(() -> {
            long reported = 0;
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    return;
                }
                long last = lastTickNanos;
                if (last == reported || System.nanoTime() - last < STALL_NANOS) continue;
                reported = last;
                StringBuilder out = new StringBuilder("[PatchBukkit] No server tick for 3 s. Threads inside PatchBukkit:");
                Thread.getAllStackTraces().forEach((thread, stack) -> {
                    if (thread == Thread.currentThread()
                        || java.util.Arrays.stream(stack).noneMatch(f -> f.getClassName().contains("patchbukkit"))) return;
                    out.append("\n  \"").append(thread.getName()).append("\" ").append(thread.getState());
                    for (StackTraceElement frame : stack) out.append("\n    at ").append(frame);
                });
                LOGGER.warning(out.toString());
            }
        }, "PatchBukkit-StallWatch");
        stallWatch.setDaemon(true);
        stallWatch.start();
    }

    public static synchronized void stopStallWatch() {
        if (stallWatch != null) {
            stallWatch.interrupt();
            stallWatch = null;
        }
    }

    /**
     * The rest of what Paper's MinecraftServer.tickChildren runs after the Bukkit scheduler: the Folia-style global and
     * entity schedulers (Simple Voice Chat starts its voice server from the global one) and chat click callbacks.
     */
    private static void tickPaperSchedulers(net.minecraft.server.dedicated.DedicatedServer server) {
        try {
            ((io.papermc.paper.threadedregions.scheduler.FoliaGlobalRegionScheduler) org.bukkit.Bukkit.getGlobalRegionScheduler()).tick();
        } catch (Throwable t) {
            LOGGER.log(Level.WARNING, "Global region scheduler tick failed", t);
        }
        for (io.papermc.paper.threadedregions.EntityScheduler entityScheduler : server.entitySchedulerTickList.getAllSchedulers()) {
            try {
                if (!entityScheduler.isRetired()) entityScheduler.executeTick();
            } catch (Throwable t) {
                LOGGER.log(Level.WARNING, "Entity scheduler tick failed", t);
            }
        }
        try {
            int tick = net.minecraft.server.MinecraftServer.currentTick;
            io.papermc.paper.adventure.providers.ClickCallbackProviderImpl.ADVENTURE_CLICK_MANAGER.handleQueue(tick);
            io.papermc.paper.adventure.providers.ClickCallbackProviderImpl.DIALOG_CLICK_MANAGER.handleQueue(tick);
        } catch (Throwable t) {
            LOGGER.log(Level.WARNING, "Click callback queue failed", t);
        }
    }

    /**
     * Executes one tick of the Paper scheduler on the calling (main) thread.
     */
    public static synchronized void heartbeat() {
        if (inPluginBootstrap || !HeadlessPaperServer.isBooted()) return;
        HEARTBEAT_COUNT.incrementAndGet();
        Boolean prevThreadState = HeadlessPaperServer.enterPrimaryThread();
        try {
            net.minecraft.server.dedicated.DedicatedServer server = HeadlessPaperServer.get();
            if (server != null && server.server != null) {
                net.minecraft.server.MinecraftServer.currentTick++;
                if (TICK_COUNT_FIELD != null) {
                    try {
                        TICK_COUNT_FIELD.setInt(server, TICK_COUNT_FIELD.getInt(server) + 1);
                    } catch (Throwable ignored) {}
                }
                Runnable queued;
                while ((queued = server.processQueue.poll()) != null) {
                    try {
                        queued.run();
                    } catch (Throwable t) {
                        LOGGER.log(Level.WARNING, "Server processQueue task failed", t);
                    }
                }
                if (RUN_ALL_TASKS_METHOD != null) {
                    try {
                        RUN_ALL_TASKS_METHOD.invoke(server);
                    } catch (Throwable t) {
                        LOGGER.log(Level.FINE, "Server runAllTasks failed", t);
                    }
                }
                EntityBridge.sweepCopies(server.getAllLevels());
                CraftServer craftServer = server.server;
                if (craftServer.getScheduler() instanceof CraftScheduler scheduler) {
                    scheduler.mainThreadHeartbeat();
                }
                tickPaperSchedulers(server);
                InventoryBridge.flushInPlaceChanges();
                org.patchbukkit.network.VirtualChannelManager.getInstance().tickChannels();
                org.patchbukkit.bootstrap.CommandBridge.checkAndSyncIfNeeded();
            }
        } catch (Throwable t) {
            LOGGER.log(Level.SEVERE, "Error in CraftScheduler heartbeat", t);
        } finally {
            HeadlessPaperServer.restoreThreadState(prevThreadState);
        }
    }
}
