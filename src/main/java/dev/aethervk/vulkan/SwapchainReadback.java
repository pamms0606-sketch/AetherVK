package dev.aethervk.vulkan;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.PointerBuffer;
import org.lwjgl.vulkan.*;
import org.slf4j.Logger;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.LongBuffer;

import static org.lwjgl.vulkan.VK10.*;

/** Experimental readback of a rendered swapchain image for the OpenGL screen bridge. */
final class SwapchainReadback {
    private final VkDevice device;
    private final int width;
    private final int height;
    private final long byteCount;
    private long buffer;
    private long memory;
    private long mapped;

    private SwapchainReadback(VkDevice device, int width, int height, long byteCount,
                              long buffer, long memory, long mapped) {
        this.device = device;
        this.width = width;
        this.height = height;
        this.byteCount = byteCount;
        this.buffer = buffer;
        this.memory = memory;
        this.mapped = mapped;
    }

    static SwapchainReadback create(VkDevice device, VkPhysicalDevice physical, int width, int height) {
        long size = Math.multiplyExact(Math.multiplyExact((long) width, height), 4L);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            LongBuffer out = stack.mallocLong(1);
            VkBufferCreateInfo info = VkBufferCreateInfo.calloc(stack)
                    .sType$Default().size(size).usage(VK_BUFFER_USAGE_TRANSFER_DST_BIT)
                    .sharingMode(VK_SHARING_MODE_EXCLUSIVE);
            check(vkCreateBuffer(device, info, null, out), "vkCreateBuffer(readback)");
            long buffer = out.get(0);
            long memory = 0L;
            try {
                VkMemoryRequirements requirements = VkMemoryRequirements.malloc(stack);
                vkGetBufferMemoryRequirements(device, buffer, requirements);
                VkPhysicalDeviceMemoryProperties properties = VkPhysicalDeviceMemoryProperties.malloc(stack);
                vkGetPhysicalDeviceMemoryProperties(physical, properties);
                int wanted = VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
                int memoryType = -1;
                // Prefer HOST_CACHED: CPU reads from uncached memory are slow on discrete GPUs.
                for (int pass = 0; pass < 2 && memoryType < 0; pass++) {
                    int flagsWanted = pass == 0 ? wanted | VK_MEMORY_PROPERTY_HOST_CACHED_BIT : wanted;
                    for (int i = 0; i < properties.memoryTypeCount(); i++) {
                        int flags = properties.memoryTypes(i).propertyFlags();
                        if ((requirements.memoryTypeBits() & (1 << i)) != 0 && (flags & flagsWanted) == flagsWanted) {
                            memoryType = i;
                            break;
                        }
                    }
                }
                if (memoryType < 0) {
                    throw new IllegalStateException("No host-visible coherent memory for swapchain readback.");
                }
                VkMemoryAllocateInfo allocation = VkMemoryAllocateInfo.calloc(stack)
                        .sType$Default().allocationSize(requirements.size()).memoryTypeIndex(memoryType);
                check(vkAllocateMemory(device, allocation, null, out), "vkAllocateMemory(readback)");
                memory = out.get(0);
                check(vkBindBufferMemory(device, buffer, memory, 0L), "vkBindBufferMemory(readback)");
                PointerBuffer mappedOut = stack.mallocPointer(1);
                check(vkMapMemory(device, memory, 0L, size, 0, mappedOut), "vkMapMemory(readback)");
                return new SwapchainReadback(device, width, height, size, buffer, memory, mappedOut.get(0));
            } catch (RuntimeException error) {
                vkDestroyBuffer(device, buffer, null);
                if (memory != 0L) {
                    vkFreeMemory(device, memory, null);
                }
                throw error;
            }
        }
    }

    /**
     * P5 path: copies an image that is already in TRANSFER_SRC_OPTIMAL (the offscreen render pass leaves
     * it there) and makes the bytes visible to the CPU after the frame fence.
     */
    void recordFromTransferSource(VkCommandBuffer commandBuffer, long image) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkBufferImageCopy.Buffer region = VkBufferImageCopy.calloc(1, stack);
            region.get(0).bufferOffset(0L).bufferRowLength(0).bufferImageHeight(0)
                    .imageSubresource(s -> s.set(VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1))
                    .imageOffset(o -> o.set(0, 0, 0))
                    .imageExtent(e -> e.set(width, height, 1));
            vkCmdCopyImageToBuffer(commandBuffer, image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, buffer, region);
            VkBufferMemoryBarrier.Buffer toHost = VkBufferMemoryBarrier.calloc(1, stack);
            toHost.get(0).sType$Default()
                    .srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                    .dstAccessMask(VK_ACCESS_HOST_READ_BIT)
                    .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .buffer(buffer).offset(0L).size(VK_WHOLE_SIZE);
            // HOST: CPU reads the buffer after the fence. COLOR_ATTACHMENT_OUTPUT: the next frame's render
            // pass rewrites this image, so it must wait for this copy (write-after-read).
            vkCmdPipelineBarrier(commandBuffer, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_PIPELINE_STAGE_HOST_BIT | VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                    0, null, toHost, null);
        }
    }

    void record(VkCommandBuffer commandBuffer, long image) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkImageMemoryBarrier.Buffer toTransfer = VkImageMemoryBarrier.calloc(1, stack);
            toTransfer.get(0).sType$Default()
                    .srcAccessMask(VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT)
                    .dstAccessMask(VK_ACCESS_TRANSFER_READ_BIT)
                    .oldLayout(KHRSwapchain.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR)
                    .newLayout(VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL)
                    .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .image(image)
                    .subresourceRange(r -> r.set(VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1));
            vkCmdPipelineBarrier(commandBuffer, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                    VK_PIPELINE_STAGE_TRANSFER_BIT, 0, null, null, toTransfer);

            VkBufferImageCopy.Buffer region = VkBufferImageCopy.calloc(1, stack);
            region.get(0).bufferOffset(0L).bufferRowLength(0).bufferImageHeight(0)
                    .imageSubresource(s -> s.set(VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1))
                    .imageOffset(o -> o.set(0, 0, 0))
                    .imageExtent(e -> e.set(width, height, 1));
            vkCmdCopyImageToBuffer(commandBuffer, image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, buffer, region);

            VkImageMemoryBarrier.Buffer toPresent = VkImageMemoryBarrier.calloc(1, stack);
            toPresent.get(0).sType$Default()
                    .srcAccessMask(VK_ACCESS_TRANSFER_READ_BIT).dstAccessMask(0)
                    .oldLayout(VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL)
                    .newLayout(KHRSwapchain.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR)
                    .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .image(image)
                    .subresourceRange(r -> r.set(VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1));
            // Make the copied bytes visible to the CPU after the frame fence. Unified memory on
            // Apple Silicon hides a missing barrier; discrete GPUs (e.g. on Linux) do not.
            VkBufferMemoryBarrier.Buffer toHost = VkBufferMemoryBarrier.calloc(1, stack);
            toHost.get(0).sType$Default()
                    .srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                    .dstAccessMask(VK_ACCESS_HOST_READ_BIT)
                    .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .buffer(buffer)
                    .offset(0L)
                    .size(VK_WHOLE_SIZE);
            vkCmdPipelineBarrier(commandBuffer, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT | VK_PIPELINE_STAGE_HOST_BIT,
                    0, null, toHost, toPresent);
        }
    }

    ByteBuffer copyBytes() {
        ByteBuffer copy = MemoryUtil.memAlloc(Math.toIntExact(byteCount));
        MemoryUtil.memCopy(mapped, MemoryUtil.memAddress(copy), byteCount);
        // The Minecraft main target must remain opaque for the platform compositor.
        // BGRA8 read as little-endian int: alpha is the top byte.
        IntBuffer pixels = copy.duplicate().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
        for (int i = 0, n = pixels.limit(); i < n; i++) {
            pixels.put(i, pixels.get(i) | 0xFF000000);
        }
        return copy;
    }

    void destroy(Logger logger) {
        if (mapped != 0L) {
            vkUnmapMemory(device, memory);
            mapped = 0L;
        }
        if (buffer != 0L) {
            vkDestroyBuffer(device, buffer, null);
            buffer = 0L;
        }
        if (memory != 0L) {
            vkFreeMemory(device, memory, null);
            memory = 0L;
        }
        logger.info("[AetherVK] Destroyed Vulkan swapchain readback resource ({}x{}).", width, height);
    }

    private static void check(int result, String operation) {
        if (result != VK_SUCCESS) {
            throw new IllegalStateException(operation + " failed with VkResult=" + result);
        }
    }
}
