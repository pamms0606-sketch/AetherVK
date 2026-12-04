package dev.aethervk.vulkan;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.util.Random;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;
import org.slf4j.Logger;

import static org.lwjgl.vulkan.VK10.*;

final class TextureImage {
    private static final boolean MINECRAFT_PREVIEW_ENABLED = Boolean.getBoolean("aethervk.showProcessedMinecraftFrame")
            || Boolean.getBoolean("aethervk.captureMinecraftFrame");
    private static final long UPDATE_FENCE_TIMEOUT_NANOS = Math.max(1L,
            Long.getLong("aethervk.textureUploadFenceTimeoutNanos", 250_000_000L));
    // Bridge capture size (the mod sets it through MinecraftFrameCapture.configureSize; 640x360 is the
    // capture default). The cube test texture is always 16x16.
    private static int previewWidth = 640;
    private static int previewHeight = 360;
    // Set in create(): the bridge capture size, or a 16x16 test texture for the cube.
    private static int texWidth = 16;
    private static int texHeight = 16;
    private static int pixelBytes = texWidth * texHeight * 4;
    // RGBA for the CPU bridge (glReadPixels RGBA); BGRA for GPU interop (bitwise copy from the IOSurface).
    private static int FORMAT = VK_FORMAT_R8G8B8A8_SRGB;
    private static final int FRAMES = TrianglePipeline.FRAMES;

    private static long image = 0L;
    private static long memory = 0L;
    private static long view = 0L;
    private static long sampler = 0L;
    private static long[] updateBuffers = new long[0];
    private static long[] updateMemories = new long[0];
    private static long[] updateMappeds = new long[0];
    private static long[] updateCommandPools = new long[0];
    private static long[] updateFences = new long[0];
    private static VkCommandBuffer[] updateCommandBuffers = new VkCommandBuffer[0];

    private TextureImage() {}

    static int width() { return texWidth; }

    static int height() { return texHeight; }

    static long updateFenceTimeoutNanos() { return UPDATE_FENCE_TIMEOUT_NANOS; }

    /** GPU interop: the texture is filled by an image copy from a BGRA IOSurface. Call before create(). */
    static void useBgraFormat(boolean bgra) {
        FORMAT = bgra ? VK_FORMAT_B8G8R8A8_SRGB : VK_FORMAT_R8G8B8A8_SRGB;
    }

    /** Mod only: size of the Minecraft preview texture. Call before create(). */
    static void configurePreviewSize(int width, int height) {
        previewWidth = width;
        previewHeight = height;
    }

    static long image() {
        return image;
    }

    static long view() {
        return view;
    }

    static long sampler() {
        return sampler;
    }

    private static void check(int result, String what) {
        if (result != VK_SUCCESS) {
            throw new IllegalStateException(what + " failed: VkResult=" + result);
        }
    }

    private static byte[] generatePixels() {
        byte[] px = new byte[pixelBytes];
        Random random = new Random(42);
        for (int y = 0; y < texHeight; y++) {
            for (int x = 0; x < texWidth; x++) {
                int i = (y * texWidth + x) * 4;
                if (MINECRAFT_PREVIEW_ENABLED) {
                    boolean checker = ((x / 40) + (y / 30)) % 2 == 0;
                    px[i] = (byte) (checker ? 96 : 32);
                    px[i + 1] = (byte) (checker ? 24 : 8);
                    px[i + 2] = (byte) (checker ? 20 : 4);
                } else {
                    int base = 90 + random.nextInt(40);
                    int red = base + 30;
                    int green = base;
                    int blue = base - 40;
                    if (x == 0 || y == 0 || x == texWidth - 1 || y == texHeight - 1) {
                        red = red * 6 / 10;
                        green = green * 6 / 10;
                        blue = blue * 6 / 10;
                    }
                    if (x < 4 && y < 4) {
                        red = 255;
                        green = 0;
                        blue = 0;
                    }
                    px[i] = (byte) clamp(red);
                    px[i + 1] = (byte) clamp(green);
                    px[i + 2] = (byte) clamp(blue);
                }
                px[i + 3] = (byte) 255;
            }
        }
        if (FORMAT == VK_FORMAT_B8G8R8A8_SRGB) {
            // GPU interop texture is BGRA: store the same placeholder colors in BGRA byte order.
            for (int i = 0; i < px.length; i += 4) {
                byte red = px[i];
                px[i] = px[i + 2];
                px[i + 2] = red;
            }
        }
        return px;
    }

    private static int clamp(int value) {
        return Math.max(0, Math.min(255, value));
    }

    static void create(VkDevice device, VkPhysicalDevice physical, VkQueue queue, int queueFamily) {
        texWidth = MINECRAFT_PREVIEW_ENABLED ? previewWidth : 16;
        texHeight = MINECRAFT_PREVIEW_ENABLED ? previewHeight : 16;
        pixelBytes = Math.multiplyExact(Math.multiplyExact(texWidth, texHeight), 4);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            byte[] pixels = generatePixels();
            long size = pixels.length;
            LongBuffer out = stack.mallocLong(1);

            VkPhysicalDeviceMemoryProperties props = VkPhysicalDeviceMemoryProperties.malloc(stack);
            vkGetPhysicalDeviceMemoryProperties(physical, props);

            VkBufferCreateInfo bufferInfo = VkBufferCreateInfo.calloc(stack)
                    .sType$Default()
                    .size(size)
                    .usage(VK_BUFFER_USAGE_TRANSFER_SRC_BIT)
                    .sharingMode(VK_SHARING_MODE_EXCLUSIVE);
            long stagingBuffer = 0L;
            long stagingMemory = 0L;
            long pool = 0L;
            try {
            check(vkCreateBuffer(device, bufferInfo, null, out), "vkCreateBuffer(staging)");
            stagingBuffer = out.get(0);

            VkMemoryRequirements bufReq = VkMemoryRequirements.malloc(stack);
            vkGetBufferMemoryRequirements(device, stagingBuffer, bufReq);
            int stagingType = MemoryTypeSelector.find(props, bufReq.memoryTypeBits(),
                    VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
            if (stagingType < 0) {
                throw new IllegalStateException("No host-visible memory type for the staging buffer.");
            }
            VkMemoryAllocateInfo stagingAlloc = VkMemoryAllocateInfo.calloc(stack)
                    .sType$Default()
                    .allocationSize(bufReq.size())
                    .memoryTypeIndex(stagingType);
            check(vkAllocateMemory(device, stagingAlloc, null, out), "vkAllocateMemory(staging)");
            stagingMemory = out.get(0);
            check(vkBindBufferMemory(device, stagingBuffer, stagingMemory, 0L), "vkBindBufferMemory(staging)");

            PointerBuffer data = stack.mallocPointer(1);
            check(vkMapMemory(device, stagingMemory, 0L, size, 0, data), "vkMapMemory(staging)");
            MemoryUtil.memByteBuffer(data.get(0), (int) size).put(pixels);
            vkUnmapMemory(device, stagingMemory);

            VkImageCreateInfo imageInfo = VkImageCreateInfo.calloc(stack)
                    .sType$Default()
                    .imageType(VK_IMAGE_TYPE_2D)
                    .format(FORMAT)
                    .mipLevels(1)
                    .arrayLayers(1)
                    .samples(VK_SAMPLE_COUNT_1_BIT)
                    .tiling(VK_IMAGE_TILING_OPTIMAL)
                    .usage(VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT)
                    .sharingMode(VK_SHARING_MODE_EXCLUSIVE)
                    .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);
            imageInfo.extent().set(texWidth, texHeight, 1);
            check(vkCreateImage(device, imageInfo, null, out), "vkCreateImage(texture)");
            image = out.get(0);

            VkMemoryRequirements imgReq = VkMemoryRequirements.malloc(stack);
            vkGetImageMemoryRequirements(device, image, imgReq);
            int imageType = MemoryTypeSelector.find(props, imgReq.memoryTypeBits(), VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
            if (imageType < 0) {
                imageType = MemoryTypeSelector.find(props, imgReq.memoryTypeBits(), 0);
            }
            if (imageType < 0) {
                throw new IllegalStateException("No memory type for the texture image.");
            }
            VkMemoryAllocateInfo imageAlloc = VkMemoryAllocateInfo.calloc(stack)
                    .sType$Default()
                    .allocationSize(imgReq.size())
                    .memoryTypeIndex(imageType);
            check(vkAllocateMemory(device, imageAlloc, null, out), "vkAllocateMemory(texture)");
            memory = out.get(0);
            check(vkBindImageMemory(device, image, memory, 0L), "vkBindImageMemory(texture)");

            VkCommandPoolCreateInfo poolInfo = VkCommandPoolCreateInfo.calloc(stack)
                    .sType$Default()
                    .flags(VK_COMMAND_POOL_CREATE_TRANSIENT_BIT)
                    .queueFamilyIndex(queueFamily);
            check(vkCreateCommandPool(device, poolInfo, null, out), "vkCreateCommandPool(upload)");
            pool = out.get(0);

            VkCommandBufferAllocateInfo cbInfo = VkCommandBufferAllocateInfo.calloc(stack)
                    .sType$Default()
                    .commandPool(pool)
                    .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                    .commandBufferCount(1);
            PointerBuffer cbOut = stack.mallocPointer(1);
            check(vkAllocateCommandBuffers(device, cbInfo, cbOut), "vkAllocateCommandBuffers(upload)");
            VkCommandBuffer cb = new VkCommandBuffer(cbOut.get(0), device);

            VkCommandBufferBeginInfo beginInfo = VkCommandBufferBeginInfo.calloc(stack)
                    .sType$Default()
                    .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
            check(vkBeginCommandBuffer(cb, beginInfo), "vkBeginCommandBuffer(upload)");

            VkImageMemoryBarrier.Buffer barrier = VkImageMemoryBarrier.calloc(1, stack);
            barrier.get(0)
                    .sType$Default()
                    .oldLayout(VK_IMAGE_LAYOUT_UNDEFINED)
                    .newLayout(VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                    .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .image(image)
                    .srcAccessMask(0)
                    .dstAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT);
            barrier.get(0).subresourceRange()
                    .aspectMask(VK_IMAGE_ASPECT_COLOR_BIT)
                    .baseMipLevel(0).levelCount(1)
                    .baseArrayLayer(0).layerCount(1);
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    0, null, null, barrier);

            VkBufferImageCopy.Buffer region = VkBufferImageCopy.calloc(1, stack);
            region.get(0).bufferOffset(0L).bufferRowLength(0).bufferImageHeight(0);
            region.get(0).imageSubresource()
                    .aspectMask(VK_IMAGE_ASPECT_COLOR_BIT)
                    .mipLevel(0).baseArrayLayer(0).layerCount(1);
            region.get(0).imageOffset().set(0, 0, 0);
            region.get(0).imageExtent().set(texWidth, texHeight, 1);
            vkCmdCopyBufferToImage(cb, stagingBuffer, image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region);

            barrier.get(0)
                    .oldLayout(VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                    .newLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
                    .srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                    .dstAccessMask(VK_ACCESS_SHADER_READ_BIT);
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                    0, null, null, barrier);

            check(vkEndCommandBuffer(cb), "vkEndCommandBuffer(upload)");

            VkSubmitInfo submit = VkSubmitInfo.calloc(stack)
                    .sType$Default()
                    .pCommandBuffers(stack.pointers(cb));
            check(vkQueueSubmit(queue, submit, VK_NULL_HANDLE), "vkQueueSubmit(upload)");
            check(vkQueueWaitIdle(queue), "vkQueueWaitIdle(upload)");
            } finally {
                // Temporary upload objects; image/memory are static and released by destroy().
                if (pool != 0L) {
                    vkDestroyCommandPool(device, pool, null);
                }
                if (stagingBuffer != 0L) {
                    vkDestroyBuffer(device, stagingBuffer, null);
                }
                if (stagingMemory != 0L) {
                    vkFreeMemory(device, stagingMemory, null);
                }
            }

            VkImageViewCreateInfo viewInfo = VkImageViewCreateInfo.calloc(stack)
                    .sType$Default()
                    .image(image)
                    .viewType(VK_IMAGE_VIEW_TYPE_2D)
                    .format(FORMAT);
            viewInfo.subresourceRange()
                    .aspectMask(VK_IMAGE_ASPECT_COLOR_BIT)
                    .baseMipLevel(0).levelCount(1)
                    .baseArrayLayer(0).layerCount(1);
            check(vkCreateImageView(device, viewInfo, null, out), "vkCreateImageView(texture)");
            view = out.get(0);

            VkSamplerCreateInfo samplerInfo = VkSamplerCreateInfo.calloc(stack)
                    .sType$Default()
                    .magFilter(VK_FILTER_NEAREST)
                    .minFilter(VK_FILTER_NEAREST)
                    .mipmapMode(VK_SAMPLER_MIPMAP_MODE_NEAREST)
                    .addressModeU(VK_SAMPLER_ADDRESS_MODE_REPEAT)
                    .addressModeV(VK_SAMPLER_ADDRESS_MODE_REPEAT)
                    .addressModeW(VK_SAMPLER_ADDRESS_MODE_REPEAT)
                    .anisotropyEnable(false)
                    .maxAnisotropy(1.0f)
                    .compareEnable(false)
                    .compareOp(VK_COMPARE_OP_ALWAYS)
                    .minLod(0.0f)
                    .maxLod(0.0f)
                    .borderColor(VK_BORDER_COLOR_INT_OPAQUE_BLACK)
                    .unnormalizedCoordinates(false);
            check(vkCreateSampler(device, samplerInfo, null, out), "vkCreateSampler");
            sampler = out.get(0);

            if (MINECRAFT_PREVIEW_ENABLED) {
                createUpdateResources(device, physical, queueFamily, stack);
            }
        }
    }

    private static void createUpdateResources(VkDevice device, VkPhysicalDevice physical,
                                              int queueFamily, MemoryStack stack) {
        updateBuffers = new long[FRAMES];
        updateMemories = new long[FRAMES];
        updateMappeds = new long[FRAMES];
        updateCommandPools = new long[FRAMES];
        updateFences = new long[FRAMES];
        updateCommandBuffers = new VkCommandBuffer[FRAMES];
        LongBuffer out = stack.mallocLong(1);
        VkBufferCreateInfo bufferInfo = VkBufferCreateInfo.calloc(stack)
                .sType$Default()
                .size(pixelBytes)
                .usage(VK_BUFFER_USAGE_TRANSFER_SRC_BIT)
                .sharingMode(VK_SHARING_MODE_EXCLUSIVE);
        VkPhysicalDeviceMemoryProperties properties = VkPhysicalDeviceMemoryProperties.malloc(stack);
        vkGetPhysicalDeviceMemoryProperties(physical, properties);
        VkCommandPoolCreateInfo poolInfo = VkCommandPoolCreateInfo.calloc(stack)
                .sType$Default()
                .flags(VK_COMMAND_POOL_CREATE_TRANSIENT_BIT | VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT)
                .queueFamilyIndex(queueFamily);
        VkFenceCreateInfo fenceInfo = VkFenceCreateInfo.calloc(stack)
                .sType$Default().flags(VK_FENCE_CREATE_SIGNALED_BIT);

        for (int frame = 0; frame < FRAMES; frame++) {
            check(vkCreateBuffer(device, bufferInfo, null, out), "vkCreateBuffer(frame upload)");
            updateBuffers[frame] = out.get(0);
            VkMemoryRequirements requirements = VkMemoryRequirements.malloc(stack);
            vkGetBufferMemoryRequirements(device, updateBuffers[frame], requirements);
            int memoryType = MemoryTypeSelector.find(properties, requirements.memoryTypeBits(),
                    VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
            if (memoryType < 0) {
                throw new IllegalStateException("No host-visible coherent memory for the frame upload buffer.");
            }
            VkMemoryAllocateInfo allocation = VkMemoryAllocateInfo.calloc(stack)
                    .sType$Default().allocationSize(requirements.size()).memoryTypeIndex(memoryType);
            check(vkAllocateMemory(device, allocation, null, out), "vkAllocateMemory(frame upload)");
            updateMemories[frame] = out.get(0);
            check(vkBindBufferMemory(device, updateBuffers[frame], updateMemories[frame], 0L),
                    "vkBindBufferMemory(frame upload)");
            PointerBuffer mapped = stack.mallocPointer(1);
            check(vkMapMemory(device, updateMemories[frame], 0L, pixelBytes, 0, mapped),
                    "vkMapMemory(frame upload)");
            updateMappeds[frame] = mapped.get(0);

            check(vkCreateCommandPool(device, poolInfo, null, out), "vkCreateCommandPool(frame upload)");
            updateCommandPools[frame] = out.get(0);
            VkCommandBufferAllocateInfo commandInfo = VkCommandBufferAllocateInfo.calloc(stack)
                    .sType$Default().commandPool(updateCommandPools[frame])
                    .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(1);
            PointerBuffer commandOut = stack.mallocPointer(1);
            check(vkAllocateCommandBuffers(device, commandInfo, commandOut),
                    "vkAllocateCommandBuffers(frame upload)");
            updateCommandBuffers[frame] = new VkCommandBuffer(commandOut.get(0), device);
            check(vkCreateFence(device, fenceInfo, null, out), "vkCreateFence(frame upload)");
            updateFences[frame] = out.get(0);
        }
    }

    static void updatePixels(VkDevice device, VkQueue queue, ByteBuffer pixels, int frame) {
        if (pixels == null || pixels.remaining() != pixelBytes || frame < 0 || frame >= FRAMES
                || updateMappeds.length != FRAMES || updateCommandBuffers.length != FRAMES) {
            throw new IllegalArgumentException("Minecraft preview pixels have the wrong size or upload resources are unavailable.");
        }

        try (MemoryStack stack = MemoryStack.stackPush()) {
            int fenceResult = vkWaitForFences(device, stack.longs(updateFences[frame]), true,
                    UPDATE_FENCE_TIMEOUT_NANOS);
            if (fenceResult == VK_TIMEOUT) {
                throw new TextureUploadTimeoutException("Texture upload fence timed out after "
                        + UPDATE_FENCE_TIMEOUT_NANOS + " ns.");
            }
            check(fenceResult, "vkWaitForFences(frame upload)");
            MemoryUtil.memCopy(MemoryUtil.memAddress(pixels), updateMappeds[frame], pixelBytes);
            VkCommandBuffer updateCommandBuffer = updateCommandBuffers[frame];
            check(vkResetCommandBuffer(updateCommandBuffer, 0), "vkResetCommandBuffer(texture update)");
            VkCommandBufferBeginInfo beginInfo = VkCommandBufferBeginInfo.calloc(stack)
                    .sType$Default()
                    .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
            check(vkBeginCommandBuffer(updateCommandBuffer, beginInfo), "vkBeginCommandBuffer(texture update)");

            VkImageMemoryBarrier.Buffer barrier = VkImageMemoryBarrier.calloc(1, stack);
            barrier.get(0)
                    .sType$Default()
                    .oldLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
                    .newLayout(VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                    .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .image(image)
                    .srcAccessMask(VK_ACCESS_SHADER_READ_BIT)
                    .dstAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT);
            barrier.get(0).subresourceRange()
                    .aspectMask(VK_IMAGE_ASPECT_COLOR_BIT)
                    .baseMipLevel(0).levelCount(1)
                    .baseArrayLayer(0).layerCount(1);
            vkCmdPipelineBarrier(updateCommandBuffer,
                    VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    0, null, null, barrier);

            VkBufferImageCopy.Buffer region = VkBufferImageCopy.calloc(1, stack);
            region.get(0)
                    .bufferOffset(0L)
                    .bufferRowLength(0)
                    .bufferImageHeight(0);
            region.get(0).imageSubresource()
                    .aspectMask(VK_IMAGE_ASPECT_COLOR_BIT)
                    .mipLevel(0).baseArrayLayer(0).layerCount(1);
            region.get(0).imageOffset().set(0, 0, 0);
            region.get(0).imageExtent().set(texWidth, texHeight, 1);
            vkCmdCopyBufferToImage(updateCommandBuffer, updateBuffers[frame], image,
                    VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region);

            barrier.get(0)
                    .oldLayout(VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                    .newLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
                    .srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                    .dstAccessMask(VK_ACCESS_SHADER_READ_BIT);
            vkCmdPipelineBarrier(updateCommandBuffer,
                    VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                    0, null, null, barrier);

            check(vkEndCommandBuffer(updateCommandBuffer), "vkEndCommandBuffer(texture update)");
            VkSubmitInfo submit = VkSubmitInfo.calloc(stack)
                    .sType$Default()
                    .pCommandBuffers(stack.pointers(updateCommandBuffer));
            check(vkResetFences(device, stack.longs(updateFences[frame])), "vkResetFences(frame upload)");
            check(vkQueueSubmit(queue, submit, updateFences[frame]), "vkQueueSubmit(texture update)");
        }
    }

    static final class TextureUploadTimeoutException extends RuntimeException {
        TextureUploadTimeoutException(String message) {
            super(message);
        }
    }

    /** Standalone test: same cleanup without log lines. */
    static void destroy(VkDevice device) {
        destroy(device, null);
    }

    /** logger may be null (no cleanup log lines). */
    static void destroy(VkDevice device, Logger logger) {
        if (device == null) {
            return;
        }
        if (logger != null) {
            logger.info("[AetherVK] Destroying TextureImage resources.");
        }
        if (sampler != 0L) {
            vkDestroySampler(device, sampler, null);
            sampler = 0L;
        }
        for (int frame = 0; frame < updateBuffers.length; frame++) {
            if (updateFences[frame] != 0L) {
                vkDestroyFence(device, updateFences[frame], null);
                updateFences[frame] = 0L;
            }
            if (updateMappeds[frame] != 0L && updateMemories[frame] != 0L) {
                vkUnmapMemory(device, updateMemories[frame]);
                updateMappeds[frame] = 0L;
            }
            if (updateCommandPools[frame] != 0L) {
                vkDestroyCommandPool(device, updateCommandPools[frame], null);
                updateCommandPools[frame] = 0L;
                updateCommandBuffers[frame] = null;
            }
            if (updateBuffers[frame] != 0L) {
                vkDestroyBuffer(device, updateBuffers[frame], null);
                updateBuffers[frame] = 0L;
            }
            if (updateMemories[frame] != 0L) {
                vkFreeMemory(device, updateMemories[frame], null);
                updateMemories[frame] = 0L;
            }
        }
        updateBuffers = new long[0];
        updateMemories = new long[0];
        updateMappeds = new long[0];
        updateCommandPools = new long[0];
        updateFences = new long[0];
        updateCommandBuffers = new VkCommandBuffer[0];
        if (logger != null) {
            logger.info("[AetherVK] TextureImage resources destroyed.");
        }
        if (view != 0L) {
            vkDestroyImageView(device, view, null);
            view = 0L;
        }
        if (image != 0L) {
            vkDestroyImage(device, image, null);
            image = 0L;
        }
        if (memory != 0L) {
            vkFreeMemory(device, memory, null);
            memory = 0L;
        }
    }
}
