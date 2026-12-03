package dev.aethervk.vulkan;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import org.slf4j.Logger;

import java.nio.LongBuffer;

import static org.lwjgl.vulkan.VK10.*;

/**
 * P5: an offscreen color + depth target for the Minecraft bridge. Rendering here instead of the test
 * window's swapchain removes acquire/present, so the bridge is no longer tied to that window's vsync.
 *
 * <p>The render pass uses the same attachment formats and sample counts as the swapchain render pass,
 * which makes it render-pass compatible: the existing graphics pipeline can draw into it unchanged.
 * Only the final layout differs (TRANSFER_SRC_OPTIMAL, ready for the readback copy).
 */
final class OffscreenTarget {
    private final VkDevice device;
    private final int width;
    private final int height;
    private long colorImage;
    private long colorMemory;
    private long colorView;
    private long depthImage;
    private long depthMemory;
    private long depthView;
    private long renderPass;
    private long framebuffer;

    private OffscreenTarget(VkDevice device, int width, int height) {
        this.device = device;
        this.width = width;
        this.height = height;
    }

    int width() { return width; }

    int height() { return height; }

    long colorImage() { return colorImage; }

    static OffscreenTarget create(VkDevice device, VkPhysicalDevice physical, int colorFormat,
                                  int width, int height, Logger logger) {
        OffscreenTarget target = new OffscreenTarget(device, width, height);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPhysicalDeviceMemoryProperties memory = VkPhysicalDeviceMemoryProperties.malloc(stack);
            vkGetPhysicalDeviceMemoryProperties(physical, memory);

            long[] color = createImage(stack, memory, colorFormat,
                    VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
                    VK_IMAGE_ASPECT_COLOR_BIT, device, width, height);
            target.colorImage = color[0];
            target.colorMemory = color[1];
            target.colorView = color[2];

            long[] depth = createImage(stack, memory, DepthBuffer.FORMAT,
                    VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT,
                    VK_IMAGE_ASPECT_DEPTH_BIT, device, width, height);
            target.depthImage = depth[0];
            target.depthMemory = depth[1];
            target.depthView = depth[2];

            target.renderPass = createRenderPass(stack, device, colorFormat);

            VkFramebufferCreateInfo framebufferInfo = VkFramebufferCreateInfo.calloc(stack)
                    .sType$Default()
                    .renderPass(target.renderPass)
                    .pAttachments(stack.longs(target.colorView, target.depthView))
                    .width(width)
                    .height(height)
                    .layers(1);
            LongBuffer out = stack.mallocLong(1);
            check(vkCreateFramebuffer(device, framebufferInfo, null, out), "vkCreateFramebuffer(offscreen)");
            target.framebuffer = out.get(0);
        } catch (RuntimeException error) {
            target.destroy(null);
            throw error;
        }
        logger.info("[AetherVK] Offscreen bridge target created ({}x{}, format {}).", width, height, colorFormat);
        return target;
    }

    /** Clears and draws the processed Minecraft image, then moves the color image to TRANSFER_SRC_OPTIMAL. */
    void record(VkCommandBuffer commandBuffer, int frame) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkClearValue.Buffer clearValues = VkClearValue.calloc(2, stack);
            clearValues.get(0).color().float32(0, 0f).float32(1, 0f).float32(2, 0f).float32(3, 1f);
            clearValues.get(1).depthStencil().set(1.0f, 0);
            VkRenderPassBeginInfo begin = VkRenderPassBeginInfo.calloc(stack)
                    .sType$Default()
                    .renderPass(renderPass)
                    .framebuffer(framebuffer)
                    .pClearValues(clearValues);
            begin.renderArea().offset().set(0, 0);
            begin.renderArea().extent().set(width, height);
            vkCmdBeginRenderPass(commandBuffer, begin, VK_SUBPASS_CONTENTS_INLINE);
            TrianglePipeline.recordFullscreen(commandBuffer, frame, width, height);
            vkCmdEndRenderPass(commandBuffer);

            // Color writes must finish (and the image move to TRANSFER_SRC) before the readback copy.
            VkImageMemoryBarrier.Buffer toTransfer = VkImageMemoryBarrier.calloc(1, stack);
            toTransfer.get(0).sType$Default()
                    .srcAccessMask(VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT)
                    .dstAccessMask(VK_ACCESS_TRANSFER_READ_BIT)
                    .oldLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL)
                    .newLayout(VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL)
                    .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .image(colorImage)
                    .subresourceRange(r -> r.set(VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1));
            vkCmdPipelineBarrier(commandBuffer, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                    VK_PIPELINE_STAGE_TRANSFER_BIT, 0, null, null, toTransfer);
        }
    }

    private static long createRenderPass(MemoryStack stack, VkDevice device, int colorFormat) {
        VkAttachmentDescription.Buffer attachments = VkAttachmentDescription.calloc(2, stack);
        attachments.get(0)
                .format(colorFormat)
                .samples(VK_SAMPLE_COUNT_1_BIT)
                .loadOp(VK_ATTACHMENT_LOAD_OP_CLEAR)
                .storeOp(VK_ATTACHMENT_STORE_OP_STORE)
                .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE)
                .stencilStoreOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
                .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED)
                .finalLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
        attachments.get(1)
                .format(DepthBuffer.FORMAT)
                .samples(VK_SAMPLE_COUNT_1_BIT)
                .loadOp(VK_ATTACHMENT_LOAD_OP_CLEAR)
                .storeOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
                .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE)
                .stencilStoreOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
                .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED)
                .finalLayout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);

        VkAttachmentReference.Buffer colorReference = VkAttachmentReference.calloc(1, stack);
        colorReference.get(0).attachment(0).layout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
        VkAttachmentReference depthReference = VkAttachmentReference.calloc(stack)
                .attachment(1).layout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);

        VkSubpassDescription.Buffer subpass = VkSubpassDescription.calloc(1, stack);
        subpass.get(0)
                .pipelineBindPoint(VK_PIPELINE_BIND_POINT_GRAPHICS)
                .colorAttachmentCount(1)
                .pColorAttachments(colorReference)
                .pDepthStencilAttachment(depthReference);

        // Must be IDENTICAL to the swapchain render pass dependency in VulkanBootstrap: render pass
        // compatibility (needed to reuse the pipeline) only allows layouts and load/store ops to differ.
        // The extra sync for the readback copy is done with explicit barriers in record()/readback.
        VkSubpassDependency.Buffer dependencies = VkSubpassDependency.calloc(1, stack);
        dependencies.get(0)
                .srcSubpass(VK_SUBPASS_EXTERNAL)
                .dstSubpass(0)
                .srcStageMask(VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT
                        | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT)
                .srcAccessMask(VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT)
                .dstStageMask(VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT
                        | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT)
                .dstAccessMask(VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT);

        VkRenderPassCreateInfo info = VkRenderPassCreateInfo.calloc(stack)
                .sType$Default()
                .pAttachments(attachments)
                .pSubpasses(subpass)
                .pDependencies(dependencies);
        LongBuffer out = stack.mallocLong(1);
        check(vkCreateRenderPass(device, info, null, out), "vkCreateRenderPass(offscreen)");
        return out.get(0);
    }

    /** Returns {image, memory, view}; destroys what it created if a later step fails. */
    private static long[] createImage(MemoryStack stack, VkPhysicalDeviceMemoryProperties memory, int format,
                                      int usage, int aspect, VkDevice device, int width, int height) {
        long[] result = new long[3];
        LongBuffer out = stack.mallocLong(1);
        try {
            VkImageCreateInfo imageInfo = VkImageCreateInfo.calloc(stack)
                    .sType$Default()
                    .imageType(VK_IMAGE_TYPE_2D)
                    .format(format)
                    .mipLevels(1)
                    .arrayLayers(1)
                    .samples(VK_SAMPLE_COUNT_1_BIT)
                    .tiling(VK_IMAGE_TILING_OPTIMAL)
                    .usage(usage)
                    .sharingMode(VK_SHARING_MODE_EXCLUSIVE)
                    .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);
            imageInfo.extent().set(width, height, 1);
            check(vkCreateImage(device, imageInfo, null, out), "vkCreateImage(offscreen)");
            result[0] = out.get(0);

            VkMemoryRequirements requirements = VkMemoryRequirements.malloc(stack);
            vkGetImageMemoryRequirements(device, result[0], requirements);
            int type = findMemoryType(memory, requirements.memoryTypeBits(), VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
            if (type < 0) {
                type = findMemoryType(memory, requirements.memoryTypeBits(), 0);
            }
            if (type < 0) {
                throw new IllegalStateException("No memory type for an offscreen image.");
            }
            VkMemoryAllocateInfo allocation = VkMemoryAllocateInfo.calloc(stack)
                    .sType$Default().allocationSize(requirements.size()).memoryTypeIndex(type);
            check(vkAllocateMemory(device, allocation, null, out), "vkAllocateMemory(offscreen)");
            result[1] = out.get(0);
            check(vkBindImageMemory(device, result[0], result[1], 0L), "vkBindImageMemory(offscreen)");

            VkImageViewCreateInfo viewInfo = VkImageViewCreateInfo.calloc(stack)
                    .sType$Default()
                    .image(result[0])
                    .viewType(VK_IMAGE_VIEW_TYPE_2D)
                    .format(format);
            viewInfo.subresourceRange().aspectMask(aspect)
                    .baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1);
            check(vkCreateImageView(device, viewInfo, null, out), "vkCreateImageView(offscreen)");
            result[2] = out.get(0);
            return result;
        } catch (RuntimeException error) {
            if (result[2] != 0L) vkDestroyImageView(device, result[2], null);
            if (result[0] != 0L) vkDestroyImage(device, result[0], null);
            if (result[1] != 0L) vkFreeMemory(device, result[1], null);
            throw error;
        }
    }

    private static int findMemoryType(VkPhysicalDeviceMemoryProperties memory, int typeBits, int wanted) {
        for (int i = 0; i < memory.memoryTypeCount(); i++) {
            if ((typeBits & (1 << i)) != 0 && (memory.memoryTypes(i).propertyFlags() & wanted) == wanted) {
                return i;
            }
        }
        return -1;
    }

    void destroy(Logger logger) {
        if (framebuffer != 0L) { vkDestroyFramebuffer(device, framebuffer, null); framebuffer = 0L; }
        if (renderPass != 0L) { vkDestroyRenderPass(device, renderPass, null); renderPass = 0L; }
        if (colorView != 0L) { vkDestroyImageView(device, colorView, null); colorView = 0L; }
        if (colorImage != 0L) { vkDestroyImage(device, colorImage, null); colorImage = 0L; }
        if (colorMemory != 0L) { vkFreeMemory(device, colorMemory, null); colorMemory = 0L; }
        if (depthView != 0L) { vkDestroyImageView(device, depthView, null); depthView = 0L; }
        if (depthImage != 0L) { vkDestroyImage(device, depthImage, null); depthImage = 0L; }
        if (depthMemory != 0L) { vkFreeMemory(device, depthMemory, null); depthMemory = 0L; }
        if (logger != null) {
            logger.info("[AetherVK] Offscreen bridge target destroyed ({}x{}).", width, height);
        }
    }

    private static void check(int result, String operation) {
        if (result != VK_SUCCESS) {
            throw new IllegalStateException(operation + " failed with VkResult=" + result);
        }
    }
}
