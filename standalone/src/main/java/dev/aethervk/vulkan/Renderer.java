package dev.aethervk.vulkan;

import org.lwjgl.glfw.GLFW;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import org.slf4j.Logger;

import java.nio.IntBuffer;
import java.util.function.Consumer;

import static org.lwjgl.vulkan.VK10.*;

final class Renderer {
    private static final int MAX_FRAMES_IN_FLIGHT = TrianglePipeline.FRAMES;
    /** Must match GRID x GRID in grid.vert. */
    static final int GRID_INSTANCES = 16 * 16;

    /** P3 step 1: fixed camera above one side of the grid, looking at its centre. */
    private static org.joml.Matrix4f cameraViewProjection() {
        return new org.joml.Matrix4f()
                .scale(1.0f, -1.0f, 1.0f)
                .perspective((float) Math.toRadians(70.0), TrianglePipeline.aspect(), 0.1f, 200.0f, true)
                .lookAt(0.0f, 12.0f, 34.0f, 0.0f, 0.0f, 0.0f, 0.0f, 1.0f, 0.0f);
    }
    private final VulkanContext context;
    private final Swapchain swapchainState;
    private final Consumer<Logger> swapchainRecreator;
    long commandPool;
    FrameContext[] frameContexts = new FrameContext[0];
    long renderPass;
    long[] framebuffers = new long[0];
    int currentFrame;
    long frameCounter;
    boolean drawFailed;
    boolean needRecreate;
    private int lastFbW;
    private int lastFbH;

    Renderer(VulkanContext context, Swapchain swapchainState, Consumer<Logger> swapchainRecreator) {
        this.context = context;
        this.swapchainState = swapchainState;
        this.swapchainRecreator = swapchainRecreator;
    }

    private static void checkVk(int result, String operation) {
        if (result != VK_SUCCESS) {
            throw new IllegalStateException(operation + " failed with VkResult=" + result);
        }
    }

    boolean drawFrame(Logger logger) {
        if (drawFailed || context.logicalDevice == null || context.graphicsQueue == null || swapchainState.handle == 0L
                || renderPass == 0L || frameContexts.length < MAX_FRAMES_IN_FLIGHT
                || swapchainState.renderFinishedSemaphores.length != swapchainState.images.length) {
            return false;
        }

        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer fbw = stack.ints(0);
            IntBuffer fbh = stack.ints(0);
            GLFW.glfwGetFramebufferSize(context.window, fbw, fbh);
            if (fbw.get(0) <= 0 || fbh.get(0) <= 0) {
                return false;
            }
            if (lastFbW == 0) {
                lastFbW = fbw.get(0);
                lastFbH = fbh.get(0);
            }
            if (needRecreate || fbw.get(0) != lastFbW || fbh.get(0) != lastFbH) {
                lastFbW = fbw.get(0);
                lastFbH = fbh.get(0);
                needRecreate = false;
                swapchainRecreator.accept(logger);
                return false;
            }

            int frame = currentFrame;

            // Wait only until the GPU has finished the frame that used this slot last time.
            int fenceWait = vkWaitForFences(context.logicalDevice, stack.longs(frameContexts[frame].inFlightFence), true, 1_000_000_000L);
            if (fenceWait == VK_TIMEOUT) {
                return false;
            }
            checkVk(fenceWait, "vkWaitForFences(frame)");

            IntBuffer imageIndex = stack.mallocInt(1);
            int acquire = org.lwjgl.vulkan.KHRSwapchain.vkAcquireNextImageKHR(
                    context.logicalDevice, swapchainState.handle, 20_000_000L,
                    frameContexts[frame].imageAvailableSemaphore, 0L, imageIndex);

            if (acquire == org.lwjgl.vulkan.KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR) {
                needRecreate = true;
                return false;
            }
            if (acquire == VK_TIMEOUT || acquire == VK_NOT_READY) {
                return false;
            }
            if (acquire != VK_SUCCESS
                    && acquire != org.lwjgl.vulkan.KHRSwapchain.VK_SUBOPTIMAL_KHR) {
                logger.warn("[AetherVK] drawFrame stopped: vkAcquireNextImageKHR returned {} (swapchain recreation is not implemented yet).", acquire);
                drawFailed = true;
                return false;
            }
            if (acquire == org.lwjgl.vulkan.KHRSwapchain.VK_SUBOPTIMAL_KHR) {
                needRecreate = true;
            }

            int index = imageIndex.get(0);
            if (index < 0 || index >= framebuffers.length) {
                logger.warn("[AetherVK] drawFrame stopped: invalid image index {}.", index);
                drawFailed = true;
                return false;
            }

            VkCommandBuffer cb = frameContexts[frame].commandBuffer;
            checkVk(vkResetCommandBuffer(cb, 0), "vkResetCommandBuffer(frame)");

            VkCommandBufferBeginInfo beginInfo =
                    VkCommandBufferBeginInfo.calloc(stack).sType$Default();
            checkVk(vkBeginCommandBuffer(cb, beginInfo), "vkBeginCommandBuffer(frame)");

            double phase = (System.nanoTime() % 2_000_000_000L) / 2_000_000_000.0;
            float red = 0.5f + 0.5f * (float) Math.sin(phase * 2.0 * Math.PI);

            org.lwjgl.vulkan.VkClearValue.Buffer clearValues =
                    org.lwjgl.vulkan.VkClearValue.calloc(2, stack);
            clearValues.get(0).color()
                    .float32(0, red)
                    .float32(1, 0.0f)
                    .float32(2, 0.0f)
                    .float32(3, 1.0f);

            org.lwjgl.vulkan.VkRect2D renderArea =
                    org.lwjgl.vulkan.VkRect2D.calloc(stack)
                            .offset(org.lwjgl.vulkan.VkOffset2D.calloc(stack).set(0, 0))
                            .extent(org.lwjgl.vulkan.VkExtent2D.calloc(stack)
                                    .set(swapchainState.width, swapchainState.height));

            clearValues.get(1).depthStencil().set(1.0f, 0);
        org.lwjgl.vulkan.VkRenderPassBeginInfo renderBeginInfo =
                    org.lwjgl.vulkan.VkRenderPassBeginInfo.calloc(stack)
                            .sType$Default()
                            .renderPass(renderPass)
                            .framebuffer(framebuffers[index])
                            .renderArea(renderArea)
                            .pClearValues(clearValues);

            vkCmdBeginRenderPass(cb, renderBeginInfo, VK_SUBPASS_CONTENTS_INLINE);
            if (VulkanBootstrap.CAMERA_MODE) {
                TrianglePipeline.recordInstanced(cb, frame, cameraViewProjection(), GRID_INSTANCES);
            } else {
                TrianglePipeline.record(cb, (float) ((System.nanoTime() % 6_000_000_000L) / 6_000_000_000.0 * 2.0 * Math.PI), frame);
            }
            vkCmdEndRenderPass(cb);
            checkVk(vkEndCommandBuffer(cb), "vkEndCommandBuffer(frame)");

            PointerBuffer cbs = stack.mallocPointer(1);
            cbs.put(cb.address()).flip();

            VkSubmitInfo submit = VkSubmitInfo.calloc(stack)
                    .sType$Default()
                    .waitSemaphoreCount(1)
                    .pWaitSemaphores(stack.longs(frameContexts[frame].imageAvailableSemaphore))
                    .pWaitDstStageMask(stack.ints(VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT))
                    .pCommandBuffers(cbs)
                    .pSignalSemaphores(stack.longs(swapchainState.renderFinishedSemaphores[index]));

            checkVk(vkResetFences(context.logicalDevice, stack.longs(frameContexts[frame].inFlightFence)), "vkResetFences(frame)");
            checkVk(vkQueueSubmit(context.graphicsQueue, submit, frameContexts[frame].inFlightFence), "vkQueueSubmit(frame)");
            currentFrame = (frame + 1) % MAX_FRAMES_IN_FLIGHT;

            org.lwjgl.vulkan.VkPresentInfoKHR present =
                    org.lwjgl.vulkan.VkPresentInfoKHR.calloc(stack)
                            .sType$Default()
                            .pWaitSemaphores(stack.longs(swapchainState.renderFinishedSemaphores[index]))
                            .swapchainCount(1)
                            .pSwapchains(stack.longs(swapchainState.handle))
                            .pImageIndices(stack.ints(index));

            int presentResult =
                    org.lwjgl.vulkan.KHRSwapchain.vkQueuePresentKHR(context.graphicsQueue, present);
            if (presentResult == org.lwjgl.vulkan.KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR) {
                needRecreate = true;
                return false;
            }
            if (presentResult == org.lwjgl.vulkan.KHRSwapchain.VK_SUBOPTIMAL_KHR) {
                needRecreate = true;
            }
            if (presentResult != VK_SUCCESS
                    && presentResult != org.lwjgl.vulkan.KHRSwapchain.VK_SUBOPTIMAL_KHR) {
                logger.warn("[AetherVK] drawFrame stopped: vkQueuePresentKHR returned {}.", presentResult);
                drawFailed = true;
                return false;
            }

            frameCounter++;
            if (frameCounter == 1 || frameCounter % 100 == 0) {
                logger.info("[AetherVK] Frame {} drawn.", frameCounter);
            }
            return true;
        } catch (Throwable error) {
            logger.warn("[AetherVK] drawFrame stopped after an error.", error);
            drawFailed = true;
            return false;
        }
    }
}
