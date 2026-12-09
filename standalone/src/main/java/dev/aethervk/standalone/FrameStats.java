package dev.aethervk.standalone;

import dev.aethervk.vulkan.VulkanBootstrap;
import org.slf4j.Logger;

import java.util.Arrays;

/**
 * Frame-time statistics for the camera mode: one log line per second, and a summary at exit that
 * skips the first two seconds (startup, shader compilation, first swapchain images).
 */
final class FrameStats {
    private static final long SECOND = 1_000_000_000L;
    private static final long WARMUP = 2 * SECOND;

    private long firstNanos = 0L;
    private long previousNanos = 0L;
    private long windowStart = 0L;
    private int windowFrames = 0;
    private long windowMax = 0L;
    private long[] samples = new long[4096];
    private int sampleCount = 0;
    private long measuredNanos = 0L;

    void frame(long now, Logger logger) {
        if (firstNanos == 0L) {
            firstNanos = now;
            previousNanos = now;
            windowStart = now;
            return;
        }
        long frameNanos = now - previousNanos;
        previousNanos = now;
        windowFrames++;
        windowMax = Math.max(windowMax, frameNanos);
        if (now - firstNanos > WARMUP) {
            if (sampleCount == samples.length) {
                samples = Arrays.copyOf(samples, samples.length * 2);
            }
            samples[sampleCount++] = frameNanos;
            measuredNanos += frameNanos;
        }
        if (now - windowStart >= SECOND) {
            double seconds = (now - windowStart) / (double) SECOND;
            String culling = VulkanBootstrap.cullingSummary();
            logger.info("[AetherVK] Frame stats: {} fps, avg {} ms, max {} ms{}.",
                    String.format("%.1f", windowFrames / seconds),
                    String.format("%.2f", (now - windowStart) / 1e6 / windowFrames),
                    String.format("%.2f", windowMax / 1e6),
                    culling == null ? "" : "; " + culling);
            windowStart = now;
            windowFrames = 0;
            windowMax = 0L;
        }
    }

    void summary(Logger logger) {
        if (sampleCount == 0) {
            logger.info("[AetherVK] Frame summary: not enough frames after the {} s warmup.", WARMUP / SECOND);
            return;
        }
        long[] sorted = Arrays.copyOf(samples, sampleCount);
        Arrays.sort(sorted);
        double averageMs = measuredNanos / 1e6 / sampleCount;
        logger.info("[AetherVK] Frame summary (after {} s warmup): {} frames, {} fps, avg {} ms, p50 {} ms, p99 {} ms, max {} ms.",
                WARMUP / SECOND, sampleCount,
                String.format("%.1f", 1000.0 / averageMs),
                String.format("%.2f", averageMs),
                String.format("%.2f", percentile(sorted, 0.50) / 1e6),
                String.format("%.2f", percentile(sorted, 0.99) / 1e6),
                String.format("%.2f", sorted[sorted.length - 1] / 1e6));
    }

    private static long percentile(long[] sorted, double fraction) {
        int index = (int) Math.ceil(fraction * sorted.length) - 1;
        return sorted[Math.max(0, Math.min(sorted.length - 1, index))];
    }
}
