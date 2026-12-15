package com.metalmc;

import com.metalmc.render.MRenderSystem;
import net.minecraft.client.Minecraft;
import net.minecraft.server.MinecraftServer;

import java.lang.management.ManagementFactory;
import java.util.Arrays;

/**
 * Shared frame-time & telemetry recorder for fair A/B benchmarking
 * between OpenGL 4.1 (-Dmetalmc.disabled=true) and Apple Metal.
 */
public final class MetalBenchRecorder {
    private static final int BENCH_SECONDS = Integer.getInteger("metalmc.benchSeconds", 0);
    private static final int WARMUP_FRAMES = 180;
    private static final int MAX_SAMPLES = 60000;

    private static boolean started = false;
    private static int warmupCount = 0;
    private static long startNs = 0L;
    private static long lastNs = 0L;
    private static final long[] FRAME_DT_NS = new long[MAX_SAMPLES];
    private static int sampleCount = 0;

    private MetalBenchRecorder() {}

    public static boolean isEnabled() {
        return BENCH_SECONDS > 0;
    }

    public static void onFrame(String backendName) {
        if (BENCH_SECONDS <= 0) return;

        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.screen != null || mc.getOverlay() != null) {
            return;
        }

        if (warmupCount < WARMUP_FRAMES) {
            warmupCount++;
            if (warmupCount == WARMUP_FRAMES) {
                long now = System.nanoTime();
                startNs = now;
                lastNs = now;
                started = true;
                MetalMCMod.LOGGER.info("[MetalMC-Bench] Warmup complete ({} frames). Measuring {}s on {}...",
                    WARMUP_FRAMES, BENCH_SECONDS, backendName);
            }
            return;
        }

        if (!started) return;

        long now = System.nanoTime();
        long dt = now - lastNs;
        lastNs = now;
        if (sampleCount < MAX_SAMPLES && dt > 0L) {
            FRAME_DT_NS[sampleCount++] = dt;
        }

        long elapsedNs = now - startNs;
        if (elapsedNs >= BENCH_SECONDS * 1_000_000_000L || sampleCount >= MAX_SAMPLES) {
            reportAndExit(backendName, elapsedNs);
        }
    }

    private static void reportAndExit(String backendName, long elapsedNs) {
        int n = sampleCount;
        if (n <= 0) n = 1;
        long[] sorted = Arrays.copyOf(FRAME_DT_NS, n);
        Arrays.sort(sorted);

        double elapsedSec = elapsedNs / 1_000_000_000.0;
        double avgFps = n / elapsedSec;
        double avgMs = (elapsedNs / (double) n) / 1_000_000.0;

        // 1% low FPS = average FPS of the slowest 1% of frames
        int worstCount = Math.max(1, n / 100);
        long worstSumNs = 0L;
        for (int i = n - worstCount; i < n; i++) {
            worstSumNs += sorted[i];
        }
        double worstAvgMs = (worstSumNs / (double) worstCount) / 1_000_000.0;
        double onePctLowFps = worstAvgMs > 0.0 ? (1000.0 / worstAvgMs) : 0.0;

        // Peak FPS = 1st percentile fastest frame (avoids single-frame timer jitter)
        long fastNs = sorted[Math.max(0, n / 100)];
        double peakFps = fastNs > 0L ? (1_000_000_000.0 / fastNs) : avgFps;

        double serverTps = 20.0;
        MinecraftServer server = Minecraft.getInstance().getSingleplayerServer();
        if (server != null) {
            float mspt = server.getAverageTickTime();
            if (mspt > 0.0f) {
                serverTps = Math.min(20.0, 1000.0 / mspt);
            }
        }

        double cpuPct = -1.0;
        try {
            var osBean = ManagementFactory.getPlatformMXBean(com.sun.management.OperatingSystemMXBean.class);
            if (osBean != null) {
                double load = osBean.getProcessCpuLoad();
                if (load >= 0.0) cpuPct = load * 100.0;
            }
        } catch (Throwable ignored) {}

        MetalMCMod.LOGGER.info(
            String.format(
                "[MetalMC-Bench] backend=%s frames=%d elapsed_s=%.2f avg_fps=%.1f one_pct_low_fps=%.1f peak_fps=%.1f avg_ms=%.2f server_tps=%.2f cpu_pct=%.1f",
                backendName, n, elapsedSec, avgFps, onePctLowFps, peakFps, avgMs, serverTps, cpuPct
            )
        );
        MRenderSystem.shutdown();
        System.exit(0);
    }
}
