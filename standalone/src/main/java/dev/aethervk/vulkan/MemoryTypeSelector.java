package dev.aethervk.vulkan;

import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;

/** Selects a compatible Vulkan memory type that contains all requested property flags. */
final class MemoryTypeSelector {
    private MemoryTypeSelector() {}

    static int find(VkPhysicalDeviceMemoryProperties properties, int compatibleTypes, int requiredFlags) {
        for (int i = 0; i < properties.memoryTypeCount(); i++) {
            if ((compatibleTypes & (1 << i)) != 0
                    && (properties.memoryTypes(i).propertyFlags() & requiredFlags) == requiredFlags) {
                return i;
            }
        }
        return -1;
    }
}
