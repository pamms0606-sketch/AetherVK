package dev.aethervk.vulkan;

import org.lwjgl.vulkan.VkCommandBuffer;

/** Command buffer and frame-slot synchronization shared by one in-flight frame. */
final class FrameContext {
    final VkCommandBuffer commandBuffer;
    long imageAvailableSemaphore;
    long inFlightFence;

    FrameContext(VkCommandBuffer commandBuffer) {
        this.commandBuffer = commandBuffer;
    }
}
