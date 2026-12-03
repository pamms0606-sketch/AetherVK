package dev.aethervk.vulkan;

/** Handles and extent/format metadata belonging to one Vulkan swapchain generation. */
final class Swapchain {
    long handle;
    long[] images = new long[0];
    long[] imageViews = new long[0];
    long[] renderFinishedSemaphores = new long[0];
    int format;
    int width;
    int height;
}
