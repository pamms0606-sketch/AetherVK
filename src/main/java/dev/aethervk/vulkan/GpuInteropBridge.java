package dev.aethervk.vulkan;

import com.mojang.blaze3d.pipeline.RenderTarget;
import org.lwjgl.PointerBuffer;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL30;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import org.slf4j.Logger;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;

import static org.lwjgl.vulkan.VK10.*;

/**
 * Opt-in bridge (-Daethervk.gpuInterop=true, MoltenVK) that moves frames between OpenGL and Vulkan
 * through two IOSurfaces instead of CPU copies. Everything happens in the same Minecraft frame:
 *
 * <pre>
 * GL:  Minecraft target --blit--> input IOSurface ; glFenceSync + glClientWaitSync
 * VK:  input --copy--> texture --fragment shader--> offscreen --copy--> output IOSurface ; fence wait
 * GL:  output IOSurface --blit (Y flip)--> Minecraft target
 * </pre>
 *
 * Both IOSurfaces are BGRA8. The Vulkan images are imported as B8G8R8A8_UNORM and copied bitwise
 * to/from the sRGB texture and offscreen target, matching the CPU bridge's byte path.
 */
public final class GpuInteropBridge {
    private static final long GL_WAIT_NANOS = 1_000_000_000L;
    private static final long VK_WAIT_NANOS = 1_000_000_000L;
    private static final int IMPORT_FORMAT = VK_FORMAT_B8G8R8A8_UNORM;
    /** Descriptor set / uniform slot used by the interop pass (the CPU path stays idle in this mode). */
    private static final int FRAME = 0;

    private static boolean failed;
    private static boolean created;
    private static int width;
    private static int height;

    private static long inputSurface;
    private static long outputSurface;
    private static int inputTexture;
    private static int inputFramebuffer;
    private static int outputTexture;
    private static int outputFramebuffer;

    private static long[] inputImage;
    private static long[] outputImage;
    private static long commandPool;
    private static VkCommandBuffer commandBuffer;
    private static long fence;
    private static boolean layoutsInitialized;

    private static long frameCount;
    private static long statsWindowStartNanos;
    private static int statsFrames;
    private static long statsSumNanos;
    private static long statsMaxNanos;
    private static long statsGlWaitSumNanos;
    private static long statsVkWaitSumNanos;

    private GpuInteropBridge() {}

    static boolean failed() {
        return failed;
    }

    /** Processes Minecraft's current frame through Vulkan and composites the result, all on the GPU. */
    public static void process(RenderTarget target, Logger logger) {
        if (failed || target == null || target.width <= 0 || target.height <= 0) {
            return;
        }
        try {
            if (!created) {
                create(logger);
            }
            long start = System.nanoTime();

            // 1) GL: Minecraft target -> input IOSurface (scaled to the bridge size).
            int previousRead = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
            int previousDraw = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
            try {
                GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, target.frameBufferId);
                GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, inputFramebuffer);
                blitWithSafeState(0, 0, target.width, target.height, 0, 0, width, height);
            } finally {
                GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, previousRead);
                GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, previousDraw);
            }
            IOSurfaceInterop.waitForGl(GL_WAIT_NANOS);
            long glDone = System.nanoTime();

            // 2) Vulkan: input -> texture -> shader -> offscreen -> output.
            runVulkan();
            long vkDone = System.nanoTime();

            // 3) GL: output IOSurface -> Minecraft target. Vulkan row 0 is the top: flip Y like the CPU path.
            try {
                GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, outputFramebuffer);
                GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, target.frameBufferId);
                blitWithSafeState(0, height, width, 0, 0, 0, target.width, target.height);
            } finally {
                GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, previousRead);
                GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, previousDraw);
            }

            long end = System.nanoTime();
            frameCount++;
            if (frameCount == 120) {
                logSamplePixels(logger);
            }
            if (frameCount == 1 || frameCount % 600 == 0) {
                logger.info("[AetherVK] GPU interop frame {} composited ({}x{}).", frameCount, width, height);
            }
            recordStats(logger, end - start, glDone - start, vkDone - glDone);
        } catch (RuntimeException error) {
            failed = true;
            logger.error("[AetherVK] GPU interop bridge failed; Minecraft keeps its own image.", error);
        }
    }

    private static void create(Logger logger) {
        OffscreenTarget offscreen = VulkanBootstrap.offscreenTarget();
        if (offscreen == null) {
            throw new IllegalStateException("No offscreen target for GPU interop.");
        }
        width = offscreen.width();
        height = offscreen.height();
        VkDevice device = VulkanBootstrap.device();
        inputSurface = IOSurfaceInterop.createSurface(width, height);
        outputSurface = IOSurfaceInterop.createSurface(width, height);
        inputTexture = IOSurfaceInterop.createRectangleTexture(inputSurface, width, height);
        outputTexture = IOSurfaceInterop.createRectangleTexture(outputSurface, width, height);
        inputFramebuffer = createFramebuffer(inputTexture, "input");
        outputFramebuffer = createFramebuffer(outputTexture, "output");
        inputImage = IOSurfaceInterop.createImportedImage(device, VulkanBootstrap.physical(), inputSurface,
                width, height, IMPORT_FORMAT, VK_IMAGE_USAGE_TRANSFER_SRC_BIT);
        outputImage = IOSurfaceInterop.createImportedImage(device, VulkanBootstrap.physical(), outputSurface,
                width, height, IMPORT_FORMAT, VK_IMAGE_USAGE_TRANSFER_DST_BIT);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            LongBuffer out = stack.mallocLong(1);
            check(vkCreateCommandPool(device, VkCommandPoolCreateInfo.calloc(stack).sType$Default()
                    .flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT)
                    .queueFamilyIndex(VulkanBootstrap.queueFamily()), null, out), "vkCreateCommandPool(interop)");
            commandPool = out.get(0);
            PointerBuffer cb = stack.mallocPointer(1);
            check(vkAllocateCommandBuffers(device, VkCommandBufferAllocateInfo.calloc(stack).sType$Default()
                    .commandPool(commandPool).level(VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(1), cb),
                    "vkAllocateCommandBuffers(interop)");
            commandBuffer = new VkCommandBuffer(cb.get(0), device);
            check(vkCreateFence(device, VkFenceCreateInfo.calloc(stack).sType$Default(), null, out),
                    "vkCreateFence(interop)");
            fence = out.get(0);
        }
        created = true;
        logger.info("[AetherVK] GPU interop bridge ready: 2 IOSurfaces {}x{} (GL_TEXTURE_RECTANGLE + VkImage), no CPU copies.",
                width, height);
    }

    private static int createFramebuffer(int texture, String name) {
        int previousDraw = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        int framebuffer = GL30.glGenFramebuffers();
        try {
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, framebuffer);
            GL30.glFramebufferTexture2D(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0,
                    IOSurfaceInterop.GL_TEXTURE_RECTANGLE, texture, 0);
            int status = GL30.glCheckFramebufferStatus(GL30.GL_DRAW_FRAMEBUFFER);
            if (status != GL30.GL_FRAMEBUFFER_COMPLETE) {
                GL30.glDeleteFramebuffers(framebuffer);
                throw new IllegalStateException("Interop " + name + " framebuffer incomplete: 0x"
                        + Integer.toHexString(status));
            }
            return framebuffer;
        } finally {
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, previousDraw);
        }
    }

    private static void runVulkan() {
        VkDevice device = VulkanBootstrap.device();
        OffscreenTarget offscreen = VulkanBootstrap.offscreenTarget();
        long texture = TextureImage.image();
        if (offscreen == null || texture == 0L || offscreen.width() != width || offscreen.height() != height) {
            throw new IllegalStateException("Vulkan bridge targets changed under the interop bridge.");
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkCommandBuffer cb = commandBuffer;
            check(vkResetCommandBuffer(cb, 0), "vkResetCommandBuffer(interop)");
            check(vkBeginCommandBuffer(cb, VkCommandBufferBeginInfo.calloc(stack).sType$Default()
                    .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)), "vkBeginCommandBuffer(interop)");

            // Imported images stay in GENERAL for their whole life (content must survive transitions).
            int importOldLayout = layoutsInitialized ? VK_IMAGE_LAYOUT_GENERAL : VK_IMAGE_LAYOUT_UNDEFINED;
            VkImageMemoryBarrier.Buffer pre = VkImageMemoryBarrier.calloc(3, stack);
            // Input: written by OpenGL (host-synchronized with glClientWaitSync) -> transfer read.
            barrier(pre.get(0), inputImage[0], 0, VK_ACCESS_TRANSFER_READ_BIT,
                    importOldLayout, VK_IMAGE_LAYOUT_GENERAL);
            // Output: last frame's copy write (and OpenGL's read, host-synchronized) -> transfer write.
            barrier(pre.get(1), outputImage[0], VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                    importOldLayout, VK_IMAGE_LAYOUT_GENERAL);
            // Texture: last frame's shader read -> transfer write.
            barrier(pre.get(2), texture, VK_ACCESS_SHADER_READ_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                    VK_PIPELINE_STAGE_TRANSFER_BIT, 0, null, null, pre);

            copy(cb, stack, inputImage[0], VK_IMAGE_LAYOUT_GENERAL, texture, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);

            VkImageMemoryBarrier.Buffer toShader = VkImageMemoryBarrier.calloc(1, stack);
            barrier(toShader.get(0), texture, VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT,
                    VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                    0, null, null, toShader);

            // Render pass + barrier to TRANSFER_SRC_OPTIMAL (same recording as the CPU bridge).
            offscreen.record(cb, FRAME);

            copy(cb, stack, offscreen.colorImage(), VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    outputImage[0], VK_IMAGE_LAYOUT_GENERAL);

            // Output write visible to the host side before OpenGL reads the IOSurface; the copy's read of
            // the offscreen image must finish before the next frame's render pass writes it (WAR).
            VkImageMemoryBarrier.Buffer post = VkImageMemoryBarrier.calloc(1, stack);
            barrier(post.get(0), outputImage[0], VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_HOST_READ_BIT,
                    VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL);
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_PIPELINE_STAGE_HOST_BIT | VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                    0, null, null, post);

            check(vkEndCommandBuffer(cb), "vkEndCommandBuffer(interop)");
            check(vkResetFences(device, stack.longs(fence)), "vkResetFences(interop)");
            check(vkQueueSubmit(VulkanBootstrap.queue(), VkSubmitInfo.calloc(stack).sType$Default()
                    .pCommandBuffers(stack.pointers(cb)), fence), "vkQueueSubmit(interop)");
            layoutsInitialized = true;
            int wait = vkWaitForFences(device, stack.longs(fence), true, VK_WAIT_NANOS);
            if (wait != VK_SUCCESS) {
                throw new IllegalStateException("Interop Vulkan fence did not complete: VkResult=" + wait);
            }
        }
    }

    /** One-time check: the same scene point in the input and the output IOSurface (output is Y-flipped). */
    private static void logSamplePixels(Logger logger) {
        int x = width / 3;
        int y = height / 3;
        int in = IOSurfaceInterop.readPixel(inputSurface, x, y);
        int out = IOSurfaceInterop.readPixel(outputSurface, x, height - 1 - y);
        logger.info("[AetherVK] GPU interop sample at ({},{}): input RGBA {},{},{},{} | output RGBA {},{},{},{}.",
                x, y, (in >> 16) & 0xFF, (in >> 8) & 0xFF, in & 0xFF, in >>> 24,
                (out >> 16) & 0xFF, (out >> 8) & 0xFF, out & 0xFF, out >>> 24);
    }

    private static void barrier(VkImageMemoryBarrier barrier, long image, int srcAccess, int dstAccess,
                                int oldLayout, int newLayout) {
        barrier.sType$Default()
                .srcAccessMask(srcAccess)
                .dstAccessMask(dstAccess)
                .oldLayout(oldLayout)
                .newLayout(newLayout)
                .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                .image(image)
                .subresourceRange(r -> r.set(VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1));
    }

    private static void copy(VkCommandBuffer cb, MemoryStack stack, long src, int srcLayout, long dst, int dstLayout) {
        VkImageCopy.Buffer region = VkImageCopy.calloc(1, stack);
        region.get(0).srcSubresource().set(VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1);
        region.get(0).dstSubresource().set(VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1);
        region.get(0).extent().set(width, height, 1);
        vkCmdCopyImage(cb, src, srcLayout, dst, dstLayout, region);
    }

    private static void blitWithSafeState(int sx0, int sy0, int sx1, int sy1, int dx0, int dy0, int dx1, int dy1) {
        boolean scissor = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            ByteBuffer mask = stack.malloc(4);
            GL11.glGetBooleanv(GL11.GL_COLOR_WRITEMASK, mask);
            try {
                GL11.glDisable(GL11.GL_SCISSOR_TEST);
                GL11.glColorMask(true, true, true, true);
                GL30.glBlitFramebuffer(sx0, sy0, sx1, sy1, dx0, dy0, dx1, dy1,
                        GL11.GL_COLOR_BUFFER_BIT, GL11.GL_LINEAR);
            } finally {
                GL11.glColorMask(mask.get(0) != 0, mask.get(1) != 0, mask.get(2) != 0, mask.get(3) != 0);
                if (scissor) {
                    GL11.glEnable(GL11.GL_SCISSOR_TEST);
                }
            }
        }
    }

    private static void recordStats(Logger logger, long totalNanos, long glNanos, long vkNanos) {
        statsFrames++;
        statsSumNanos += totalNanos;
        statsMaxNanos = Math.max(statsMaxNanos, totalNanos);
        statsGlWaitSumNanos += glNanos;
        statsVkWaitSumNanos += vkNanos;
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
        // Latency is 0 frames by construction: the result is composited in the same frame it was captured.
        logger.info("[AetherVK] Interop stats: Minecraft {} fps | new Vulkan images {}/s | bridge time avg {} ms "
                        + "(GL blit+wait {} ms, Vulkan {} ms), max {} ms.",
                net.minecraft.client.Minecraft.getInstance().getFps(),
                Math.round(statsFrames / seconds),
                ms(statsSumNanos / (double) statsFrames), ms(statsGlWaitSumNanos / (double) statsFrames),
                ms(statsVkWaitSumNanos / (double) statsFrames), ms(statsMaxNanos));
        statsWindowStartNanos = now;
        statsFrames = 0;
        statsSumNanos = 0L;
        statsMaxNanos = 0L;
        statsGlWaitSumNanos = 0L;
        statsVkWaitSumNanos = 0L;
    }

    private static String ms(double nanos) {
        return String.format(java.util.Locale.ROOT, "%.2f", nanos / 1_000_000.0);
    }

    private static void check(int result, String operation) {
        if (result != VK_SUCCESS) {
            throw new IllegalStateException(operation + " failed with VkResult=" + result);
        }
    }

    /** OpenGL resources; call on the render thread with the GL context current. */
    public static void closeGl() {
        if (inputFramebuffer != 0) GL30.glDeleteFramebuffers(inputFramebuffer);
        if (outputFramebuffer != 0) GL30.glDeleteFramebuffers(outputFramebuffer);
        if (inputTexture != 0) GL11.glDeleteTextures(inputTexture);
        if (outputTexture != 0) GL11.glDeleteTextures(outputTexture);
        inputFramebuffer = outputFramebuffer = inputTexture = outputTexture = 0;
    }

    /** Vulkan resources and the IOSurfaces; the device must be idle. */
    static void destroyVulkan(VkDevice device) {
        if (device != null) {
            if (fence != 0L) vkDestroyFence(device, fence, null);
            if (commandPool != 0L) vkDestroyCommandPool(device, commandPool, null);
            for (long[] imported : new long[][] {inputImage, outputImage}) {
                if (imported != null) {
                    vkDestroyImage(device, imported[0], null);
                    vkFreeMemory(device, imported[1], null);
                }
            }
        }
        fence = 0L;
        commandPool = 0L;
        commandBuffer = null;
        inputImage = outputImage = null;
        IOSurfaceInterop.release(inputSurface);
        IOSurfaceInterop.release(outputSurface);
        inputSurface = outputSurface = 0L;
        created = false;
        layoutsInitialized = false;
    }
}
