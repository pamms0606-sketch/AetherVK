package dev.aethervk.vulkan;

import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkInstance;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkQueue;

/** Owns the Vulkan instance, selected device, presentation surface, and GLFW window. */
final class VulkanContext {
    VkInstance instance;
    VkDevice logicalDevice;
    VkPhysicalDevice physicalDevice;
    VkQueue graphicsQueue;
    int graphicsQueueFamily = -1;
    long surface;
    long window;
}
