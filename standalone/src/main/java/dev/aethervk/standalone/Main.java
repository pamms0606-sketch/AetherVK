package dev.aethervk.standalone;

import dev.aethervk.vulkan.FreeCamera;
import dev.aethervk.vulkan.VulkanBootstrap;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.glfw.GLFWErrorCallback;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Minimal standalone launcher: the same cube as the mod, without Minecraft. */
public final class Main {
    private Main() {}

    public static void main(String[] args) {
        Logger logger = LoggerFactory.getLogger("AetherVK");
        long maxFrames = readMaxFrames(logger);
        if (maxFrames < 0) {
            return;
        }
        boolean resizeTest = "1".equals(System.getenv("AETHERVK_RESIZE_TEST"));
        long maxSeconds = readPositiveEnv("AETHERVK_MAX_SECONDS", logger);
        if (maxSeconds < 0) {
            return;
        }
        FrameStats stats = "1".equals(System.getenv("AETHERVK_CAMERA")) ? new FrameStats() : null;
        GLFWErrorCallback errorCallback = GLFWErrorCallback.createPrint(System.err);
        GLFW.glfwSetErrorCallback(errorCallback);
        if (!GLFW.glfwInit()) {
            logger.error("[AetherVK] glfwInit failed.");
            errorCallback.free();
            System.exit(1);
        }
        try {
            VulkanBootstrap.initialize(logger);
            long drawnFrames = 0;
            long lastFrameNanos = 0L;
            long deadline = maxSeconds > 0 ? System.nanoTime() + maxSeconds * 1_000_000_000L : Long.MAX_VALUE;
            while (VulkanBootstrap.isRunning() && (maxFrames == 0 || drawnFrames < maxFrames)
                    && System.nanoTime() < deadline) {
                GLFW.glfwPollEvents();
                FreeCamera.tick(logger);
                if (VulkanBootstrap.drawFrame(logger)) {
                    drawnFrames++;
                    long now = System.nanoTime();
                    // Report visible hitches (e.g. around a resize): a gap of 100 ms or more between frames.
                    if (lastFrameNanos != 0L && now - lastFrameNanos >= 100_000_000L) {
                        logger.info("[AetherVK] Frame stall: {} ms before frame {}.",
                                (now - lastFrameNanos) / 1_000_000L, drawnFrames);
                    }
                    if (stats != null) {
                        stats.frame(now, logger);
                    }
                    lastFrameNanos = now;
                    if (resizeTest && drawnFrames == 120) {
                        logger.info("[AetherVK] Resize test: requesting 800x600 and an alternate supported surface format.");
                        VulkanBootstrap.resizeWindowForTest(800, 600);
                    } else if (resizeTest && drawnFrames == 260) {
                        logger.info("[AetherVK] Resize test: requesting 900x600 and toggling the supported surface format back.");
                        VulkanBootstrap.resizeWindowForTest(900, 600);
                    }
                }
            }
            if (stats != null) {
                stats.summary(logger);
            }
            if (maxSeconds > 0 && System.nanoTime() >= deadline) {
                logger.info("[AetherVK] Reached --seconds={} ({} frames drawn); shutting down.", maxSeconds, drawnFrames);
            }
            if (maxFrames > 0 && drawnFrames == maxFrames) {
                logger.info("[AetherVK] Reached --max-frames={} drawn frames; shutting down.", maxFrames);
            }
        } finally {
            VulkanBootstrap.shutdown(logger);
            GLFW.glfwTerminate();
            errorCallback.free();
        }
    }

    /** 0 when unset, the value when it is a positive integer, -1 (after logging) when it is invalid. */
    private static long readPositiveEnv(String name, Logger logger) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            return 0;
        }
        try {
            long parsed = Long.parseLong(value.trim());
            if (parsed > 0) {
                return parsed;
            }
        } catch (NumberFormatException ignored) {
            // Report below.
        }
        logger.error("[AetherVK] {} must be a positive integer; got '{}'.", name, value);
        return -1;
    }

    private static long readMaxFrames(Logger logger) {
        String value = System.getenv("AETHERVK_MAX_FRAMES");
        if (value == null || value.isBlank()) {
            return 0;
        }
        try {
            long maxFrames = Long.parseLong(value);
            if (maxFrames > 0) {
                return maxFrames;
            }
        } catch (NumberFormatException ignored) {
            // Report invalid values below.
        }
        logger.error("[AetherVK] AETHERVK_MAX_FRAMES must be a positive integer; got '{}'.", value);
        return -1;
    }
}
