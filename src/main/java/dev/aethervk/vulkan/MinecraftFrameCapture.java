package dev.aethervk.vulkan;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.pipeline.RenderTarget;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL32;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;

import java.nio.ByteBuffer;

/** Copies a small, throttled preview of Minecraft's OpenGL color target to CPU memory. */
public final class MinecraftFrameCapture {
    // Bridge processing size. Chosen once with configureSize() before the first capture; Minecraft's
    // framebuffer is scaled to it by the blit, so a later window resize does not invalidate it.
    private static int captureWidth = 640;
    private static int captureHeight = 360;
    private static int byteCount = captureWidth * captureHeight * 4;
    private static final long MIN_CAPTURE_INTERVAL_NANOS =
            // Processed output: capture every Minecraft frame; a fixed interval halves the image rate.
            Boolean.getBoolean("aethervk.showProcessedMinecraftFrame") ? 0L : 200_000_000L;
    private static final int PBO_COUNT = 3;
    private static final int[] pixelBuffers = new int[PBO_COUNT];
    private static final long[] readFences = new long[PBO_COUNT];
    private static final boolean[] readPending = new boolean[PBO_COUNT];
    private static final long[] readIssuedNanos = new long[PBO_COUNT];
    private static volatile long latestFrameCaptureNanos;
    private static volatile long takenFrameCaptureNanos;
    private static volatile long latestProcessedCaptureNanos;

    // Once-per-second bridge statistics (what the player actually sees vs. Minecraft's FPS counter).
    private static long statsWindowStartNanos;
    private static int statsNewImages;
    private static int statsComposites;
    private static long statsLatencySumNanos;
    private static long statsLatencyMaxNanos;

    private static int framebuffer;
    private static int texture;
    private static int processedFramebuffer;
    private static int processedTexture;
    private static int processedWidth;
    private static int processedHeight;
    private static boolean hasProcessedFrame;
    private static long processedPresentCount;
    private static long lastProcessedUploadNanos;
    private static boolean compositingPaused;
    /** Stop compositing when Vulkan has not produced a frame recently (minimized/occluded window). */
    private static final long PROCESSED_STALE_NANOS = 250_000_000L;
    private static long lastCaptureNanos;
    private static long captureCount;
    private static boolean failed;
    private static volatile ByteBuffer latestFrame;
    private static volatile ByteBuffer latestProcessedFrame;

    private MinecraftFrameCapture() {}

    /** Must be called before Vulkan starts and before the first capture. */
    public static void configureSize(int width, int height) {
        if (pixelBuffers[0] != 0 || framebuffer != 0) {
            throw new IllegalStateException("Capture size must be configured before the first capture.");
        }
        captureWidth = width;
        captureHeight = height;
        byteCount = Math.multiplyExact(Math.multiplyExact(width, height), 4);
        TextureImage.configurePreviewSize(width, height);
    }

    public static int width() { return captureWidth; }

    public static int height() { return captureHeight; }

    public static void capture(RenderTarget source, Logger logger) {
        if (failed || source == null || source.width <= 0 || source.height <= 0) {
            return;
        }
        try {
            collectCompletedReadbacks(logger);
        } catch (RuntimeException error) {
            failed = true;
            logger.error("[AetherVK] Minecraft framebuffer readback failed; Vulkan preview capture is disabled.", error);
            return;
        }
        long now = System.nanoTime();
        if (now - lastCaptureNanos < MIN_CAPTURE_INTERVAL_NANOS) {
            return;
        }
        lastCaptureNanos = now;

        try {
            ensureTarget();
            ensurePixelBuffers();
            int slot = findFreePixelBuffer();
            if (slot < 0) {
                return;
            }
            int previousReadFramebuffer = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
            int previousDrawFramebuffer = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
            int previousPackAlignment = GL11.glGetInteger(GL11.GL_PACK_ALIGNMENT);
            int previousPackRowLength = GL11.glGetInteger(GL12.GL_PACK_ROW_LENGTH);
            int previousPackSkipRows = GL11.glGetInteger(GL12.GL_PACK_SKIP_ROWS);
            int previousPackSkipPixels = GL11.glGetInteger(GL12.GL_PACK_SKIP_PIXELS);
            int previousPackBuffer = GL11.glGetInteger(GL21.GL_PIXEL_PACK_BUFFER_BINDING);
            try {
                GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, source.frameBufferId);
                GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, framebuffer);
                blitWithSafeState(() -> GL30.glBlitFramebuffer(0, 0, source.width, source.height,
                        0, 0, captureWidth, captureHeight, GL11.GL_COLOR_BUFFER_BIT, GL11.GL_LINEAR));
                GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, framebuffer);
                GL11.glPixelStorei(GL11.GL_PACK_ALIGNMENT, 1);
                GL11.glPixelStorei(GL12.GL_PACK_ROW_LENGTH, 0);
                GL11.glPixelStorei(GL12.GL_PACK_SKIP_ROWS, 0);
                GL11.glPixelStorei(GL12.GL_PACK_SKIP_PIXELS, 0);
                GL21.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, pixelBuffers[slot]);
                GL11.glReadPixels(0, 0, captureWidth, captureHeight, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, 0L);
                readFences[slot] = GL32.glFenceSync(GL32.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
                if (readFences[slot] == 0L) {
                    throw new IllegalStateException("OpenGL could not create a fence for a pixel readback.");
                }
                readPending[slot] = true;
                readIssuedNanos[slot] = System.nanoTime();
            } finally {
                GL11.glPixelStorei(GL11.GL_PACK_ALIGNMENT, previousPackAlignment);
                GL11.glPixelStorei(GL12.GL_PACK_ROW_LENGTH, previousPackRowLength);
                GL11.glPixelStorei(GL12.GL_PACK_SKIP_ROWS, previousPackSkipRows);
                GL11.glPixelStorei(GL12.GL_PACK_SKIP_PIXELS, previousPackSkipPixels);
                GL21.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, previousPackBuffer);
                GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, previousReadFramebuffer);
                GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, previousDrawFramebuffer);
            }
        } catch (RuntimeException error) {
            failed = true;
            logger.error("[AetherVK] Minecraft framebuffer capture failed; Vulkan preview capture is disabled.", error);
        }
    }

    private static void ensurePixelBuffers() {
        int previousPackBuffer = GL11.glGetInteger(GL21.GL_PIXEL_PACK_BUFFER_BINDING);
        try {
            for (int i = 0; i < PBO_COUNT; i++) {
                if (pixelBuffers[i] != 0) {
                    continue;
                }
                pixelBuffers[i] = GL15.glGenBuffers();
                GL21.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, pixelBuffers[i]);
                GL15.glBufferData(GL21.GL_PIXEL_PACK_BUFFER, byteCount, GL15.GL_STREAM_READ);
            }
        } finally {
            GL21.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, previousPackBuffer);
        }
    }

    private static int findFreePixelBuffer() {
        for (int i = 0; i < PBO_COUNT; i++) {
            if (!readPending[i]) {
                return i;
            }
        }
        return -1;
    }

    private static void collectCompletedReadbacks(Logger logger) {
        for (int i = 0; i < PBO_COUNT; i++) {
            if (!readPending[i]) {
                continue;
            }
            int status = GL32.glClientWaitSync(readFences[i], 0, 0L);
            if (status == GL32.GL_TIMEOUT_EXPIRED) {
                continue;
            }
            if (status != GL32.GL_ALREADY_SIGNALED && status != GL32.GL_CONDITION_SATISFIED) {
                throw new IllegalStateException("Unexpected OpenGL pixel readback fence status: 0x"
                        + Integer.toHexString(status));
            }
            int previousPackBuffer = GL11.glGetInteger(GL21.GL_PIXEL_PACK_BUFFER_BINDING);
            ByteBuffer mapped = null;
            ByteBuffer pixels = null;
            try {
                GL21.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, pixelBuffers[i]);
                mapped = GL30.glMapBufferRange(GL21.GL_PIXEL_PACK_BUFFER, 0L, byteCount, GL30.GL_MAP_READ_BIT);
                if (mapped == null || mapped.remaining() < byteCount) {
                    throw new IllegalStateException("OpenGL could not map a completed pixel readback buffer.");
                }
                pixels = MemoryUtil.memAlloc(byteCount);
                mapped.limit(byteCount);
                pixels.put(mapped).flip();
                if (!GL15.glUnmapBuffer(GL21.GL_PIXEL_PACK_BUFFER)) {
                    throw new IllegalStateException("OpenGL reported corrupted pixel readback buffer contents.");
                }
                mapped = null;
            } catch (RuntimeException | Error error) {
                if (pixels != null) {
                    MemoryUtil.memFree(pixels);
                }
                throw error;
            } finally {
                if (mapped != null) {
                    GL15.glUnmapBuffer(GL21.GL_PIXEL_PACK_BUFFER);
                }
                GL21.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, previousPackBuffer);
            }
            GL32.glDeleteSync(readFences[i]);
            readFences[i] = 0L;
            readPending[i] = false;
            ByteBuffer previous = latestFrame;
            latestFrame = pixels;
            latestFrameCaptureNanos = readIssuedNanos[i];
            pixels = null;
            if (previous != null) {
                MemoryUtil.memFree(previous);
            }
            captureCount++;
            if (captureCount == 1 || captureCount % 25 == 0) {
                logger.info("[AetherVK] Captured Minecraft framebuffer preview {} ({}x{} -> {}x{}).",
                        captureCount, captureWidth, captureHeight, captureWidth, captureHeight);
            }
        }
    }

    private static void ensureTarget() {
        if (framebuffer != 0 && texture != 0) {
            return;
        }

        int previousDrawFramebuffer = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        int previousTexture = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        try {
            texture = GL11.glGenTextures();
            GlStateManager._bindTexture(texture);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, captureWidth, captureHeight, 0,
                    GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, (ByteBuffer) null);

            framebuffer = GL30.glGenFramebuffers();
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, framebuffer);
            GL30.glFramebufferTexture2D(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0,
                    GL11.GL_TEXTURE_2D, texture, 0);
            int status = GL30.glCheckFramebufferStatus(GL30.GL_DRAW_FRAMEBUFFER);
            if (status != GL30.GL_FRAMEBUFFER_COMPLETE) {
                throw new IllegalStateException("Preview framebuffer is incomplete: 0x" + Integer.toHexString(status));
            }
        } catch (RuntimeException | Error error) {
            deleteTarget();
            throw error;
        } finally {
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, previousDrawFramebuffer);
            GlStateManager._bindTexture(previousTexture);
        }
    }

    /** Transfers ownership of the newest captured frame to the caller. */
    public static ByteBuffer takeLatest() {
        ByteBuffer frame = latestFrame;
        latestFrame = null;
        if (frame != null) {
            takenFrameCaptureNanos = latestFrameCaptureNanos;
        }
        return frame;
    }

    /** Queues ownership of a Vulkan BGRA8 swapchain readback for the next OpenGL render stage. */
    /** Capture time of the frame most recently returned by {@link #takeLatest()}. */
    public static long takenFrameCaptureNanos() {
        return takenFrameCaptureNanos;
    }

    public static void queueProcessed(ByteBuffer pixels, long captureNanos) {
        ByteBuffer previous = latestProcessedFrame;
        latestProcessedFrame = pixels;
        latestProcessedCaptureNanos = captureNanos;
        if (previous != null) {
            MemoryUtil.memFree(previous);
        }
    }

    /** Uploads the latest Vulkan result and composites it over the current Minecraft target. */
    public static void presentProcessed(RenderTarget target, int width, int height, Logger logger) {
        if (target == null || target.width <= 0 || target.height <= 0 || width <= 0 || height <= 0) {
            return;
        }
        ByteBuffer pixels = latestProcessedFrame;
        if (pixels != null) {
            latestProcessedFrame = null;
            long expectedBytes = (long) width * height * 4L;
            if (pixels.remaining() != expectedBytes) {
                // Frame queued before a swapchain resize; drop it quietly and wait for the next one.
                MemoryUtil.memFree(pixels);
                pixels = null;
            }
        }
        if (pixels != null) {
            try {
                ensureProcessedTarget(width, height);
                int previousTexture = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
                int previousUnpackAlignment = GL11.glGetInteger(GL11.GL_UNPACK_ALIGNMENT);
                int previousUnpackRowLength = GL11.glGetInteger(GL12.GL_UNPACK_ROW_LENGTH);
                int previousUnpackSkipRows = GL11.glGetInteger(GL12.GL_UNPACK_SKIP_ROWS);
                int previousUnpackSkipPixels = GL11.glGetInteger(GL12.GL_UNPACK_SKIP_PIXELS);
                int previousUnpackBuffer = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
                try {
                    GL21.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
                    GlStateManager._bindTexture(processedTexture);
                    GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 1);
                    GL11.glPixelStorei(GL12.GL_UNPACK_ROW_LENGTH, 0);
                    GL11.glPixelStorei(GL12.GL_UNPACK_SKIP_ROWS, 0);
                    GL11.glPixelStorei(GL12.GL_UNPACK_SKIP_PIXELS, 0);
                    int expectedBytes = Math.multiplyExact(Math.multiplyExact(width, height), 4);
                    if (!pixels.isDirect() || pixels.remaining() != expectedBytes) {
                        throw new IllegalStateException("Vulkan readback buffer size mismatch: expected "
                                + expectedBytes + " bytes, got " + pixels.remaining());
                    }
                    GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, width, height,
                            GL12_BGRA, GL11.GL_UNSIGNED_BYTE, pixels);
                    hasProcessedFrame = true;
                    lastProcessedUploadNanos = System.nanoTime();
                    long captureNanos = latestProcessedCaptureNanos;
                    if (captureNanos != 0L) {
                        long latency = lastProcessedUploadNanos - captureNanos;
                        statsLatencySumNanos += latency;
                        statsLatencyMaxNanos = Math.max(statsLatencyMaxNanos, latency);
                    }
                    statsNewImages++;
                } finally {
                    GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, previousUnpackAlignment);
                    GL11.glPixelStorei(GL12.GL_UNPACK_ROW_LENGTH, previousUnpackRowLength);
                    GL11.glPixelStorei(GL12.GL_UNPACK_SKIP_ROWS, previousUnpackSkipRows);
                    GL11.glPixelStorei(GL12.GL_UNPACK_SKIP_PIXELS, previousUnpackSkipPixels);
                    GlStateManager._bindTexture(previousTexture);
                    GL21.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, previousUnpackBuffer);
                }
            } catch (RuntimeException | Error error) {
                logger.warn("[AetherVK] Could not upload Vulkan output to the Minecraft OpenGL target; keeping the game renderer visible.", error);
                return;
            } finally {
                MemoryUtil.memFree(pixels);
            }
        }
        if (!hasProcessedFrame) {
            return;
        }
        boolean stale = System.nanoTime() - lastProcessedUploadNanos > PROCESSED_STALE_NANOS;
        if (stale != compositingPaused) {
            compositingPaused = stale;
            logger.info(stale
                    ? "[AetherVK] No fresh Vulkan output for 250 ms; pausing composition (vanilla image shown)."
                    : "[AetherVK] Fresh Vulkan output again; composition resumed.");
        }
        if (stale) {
            return;
        }

        int previousReadFramebuffer = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        int previousDrawFramebuffer = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        try {
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, processedFramebuffer);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, target.frameBufferId);
            // Vulkan image row zero maps to the top; reverse the source Y coordinates for OpenGL.
            blitWithSafeState(() -> GL30.glBlitFramebuffer(0, height, width, 0, 0, 0, target.width, target.height,
                    GL11.GL_COLOR_BUFFER_BIT, GL11.GL_LINEAR));
            processedPresentCount++;
            statsComposites++;
            logStatsIfDue(logger);
            if (processedPresentCount == 1 || processedPresentCount % 600 == 0) {
                logger.info("[AetherVK] Composited Vulkan-processed frame {} onto Minecraft's OpenGL target.", processedPresentCount);
            }
        } finally {
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, previousReadFramebuffer);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, previousDrawFramebuffer);
        }
    }

    private static final int GL12_BGRA = 0x80E1;

    private static void logStatsIfDue(Logger logger) {
        long now = System.nanoTime();
        if (statsWindowStartNanos == 0L) {
            statsWindowStartNanos = now;
            return;
        }
        long elapsed = now - statsWindowStartNanos;
        if (elapsed < 1_000_000_000L) {
            return;
        }
        double seconds = elapsed / 1_000_000_000.0;
        logger.info("[AetherVK] Bridge stats: Minecraft {} fps | new Vulkan images {}/s | composites {}/s | "
                        + "latency capture->screen avg {} ms, max {} ms.",
                net.minecraft.client.Minecraft.getInstance().getFps(),
                Math.round(statsNewImages / seconds), Math.round(statsComposites / seconds),
                statsNewImages == 0 ? "-" : String.format(java.util.Locale.ROOT, "%.1f",
                        statsLatencySumNanos / 1_000_000.0 / statsNewImages),
                String.format(java.util.Locale.ROOT, "%.1f", statsLatencyMaxNanos / 1_000_000.0));
        statsWindowStartNanos = now;
        statsNewImages = 0;
        statsComposites = 0;
        statsLatencySumNanos = 0L;
        statsLatencyMaxNanos = 0L;
    }

    private static void blitWithSafeState(Runnable blit) {
        boolean scissorWasEnabled = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            ByteBuffer previousColorMask = stack.malloc(4);
            GL11.glGetBooleanv(GL11.GL_COLOR_WRITEMASK, previousColorMask);
            try {
                GL11.glDisable(GL11.GL_SCISSOR_TEST);
                GL11.glColorMask(true, true, true, true);
                blit.run();
            } finally {
                GL11.glColorMask(previousColorMask.get(0) != 0, previousColorMask.get(1) != 0,
                        previousColorMask.get(2) != 0, previousColorMask.get(3) != 0);
                if (scissorWasEnabled) {
                    GL11.glEnable(GL11.GL_SCISSOR_TEST);
                } else {
                    GL11.glDisable(GL11.GL_SCISSOR_TEST);
                }
            }
        }
    }

    private static void ensureProcessedTarget(int width, int height) {
        if (processedFramebuffer != 0 && processedTexture != 0
                && processedWidth == width && processedHeight == height) {
            return;
        }
        deleteProcessedTarget();
        int previousDrawFramebuffer = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        int previousTexture = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        int previousUnpackBuffer = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
        try {
            GL21.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
            processedTexture = GL11.glGenTextures();
            GlStateManager._bindTexture(processedTexture);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, width, height, 0,
                    GL12_BGRA, GL11.GL_UNSIGNED_BYTE, (ByteBuffer) null);
            processedFramebuffer = GL30.glGenFramebuffers();
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, processedFramebuffer);
            GL30.glFramebufferTexture2D(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0,
                    GL11.GL_TEXTURE_2D, processedTexture, 0);
            int status = GL30.glCheckFramebufferStatus(GL30.GL_DRAW_FRAMEBUFFER);
            if (status != GL30.GL_FRAMEBUFFER_COMPLETE) {
                throw new IllegalStateException("Processed output framebuffer is incomplete: 0x" + Integer.toHexString(status));
            }
            processedWidth = width;
            processedHeight = height;
        } catch (RuntimeException | Error error) {
            deleteProcessedTarget();
            throw error;
        } finally {
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, previousDrawFramebuffer);
            GlStateManager._bindTexture(previousTexture);
            GL21.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, previousUnpackBuffer);
        }
    }

    private static void deleteProcessedTarget() {
        if (processedFramebuffer != 0) {
            GL30.glDeleteFramebuffers(processedFramebuffer);
            processedFramebuffer = 0;
        }
        if (processedTexture != 0) {
            GL11.glDeleteTextures(processedTexture);
            processedTexture = 0;
        }
        processedWidth = 0;
        processedHeight = 0;
        hasProcessedFrame = false;
    }

    public static void close(Logger logger) {
        logger.info("[AetherVK] Closing Minecraft OpenGL capture resources.");
        ByteBuffer frame = latestFrame;
        latestFrame = null;
        if (frame != null) {
            MemoryUtil.memFree(frame);
        }
        ByteBuffer processed = latestProcessedFrame;
        latestProcessedFrame = null;
        if (processed != null) {
            MemoryUtil.memFree(processed);
        }
        for (int i = 0; i < PBO_COUNT; i++) {
            if (readFences[i] != 0L) {
                GL32.glDeleteSync(readFences[i]);
                readFences[i] = 0L;
            }
            readPending[i] = false;
            if (pixelBuffers[i] != 0) {
                GL15.glDeleteBuffers(pixelBuffers[i]);
                pixelBuffers[i] = 0;
            }
        }
        deleteTarget();
        deleteProcessedTarget();
        logger.info("[AetherVK] Minecraft OpenGL capture resources closed.");
    }

    private static void deleteTarget() {
        if (framebuffer != 0) {
            GL30.glDeleteFramebuffers(framebuffer);
            framebuffer = 0;
        }
        if (texture != 0) {
            GL11.glDeleteTextures(texture);
            texture = 0;
        }
    }
}
