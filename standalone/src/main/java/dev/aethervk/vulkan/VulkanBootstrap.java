package dev.aethervk.vulkan;

import org.lwjgl.PointerBuffer;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.glfw.GLFWVulkan;
import org.lwjgl.vulkan.KHRSurface;
import org.lwjgl.vulkan.VkSurfaceCapabilitiesKHR;
import org.lwjgl.vulkan.VkSurfaceFormatKHR;
import org.lwjgl.vulkan.VkSwapchainCreateInfoKHR;
import org.lwjgl.vulkan.VkExtent2D;
import org.lwjgl.vulkan.VkImageViewCreateInfo;
import org.lwjgl.vulkan.VkComponentMapping;
import org.lwjgl.vulkan.VkImageSubresourceRange;
import org.lwjgl.vulkan.VkCommandPoolCreateInfo;
import org.lwjgl.vulkan.VkCommandBufferAllocateInfo;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkCommandBufferBeginInfo;
import org.lwjgl.vulkan.VkSubmitInfo;
import org.lwjgl.vulkan.VkSemaphoreCreateInfo;
import org.lwjgl.vulkan.VkFenceCreateInfo;
import org.lwjgl.vulkan.VkAttachmentDescription;
import org.lwjgl.vulkan.VkAttachmentReference;
import org.lwjgl.vulkan.VkSubpassDescription;
import org.lwjgl.vulkan.VkRenderPassCreateInfo;
import org.lwjgl.vulkan.VkFramebufferCreateInfo;
import org.lwjgl.system.Configuration;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRPortabilityEnumeration;
import org.lwjgl.vulkan.VK;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkApplicationInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkDeviceCreateInfo;
import org.lwjgl.vulkan.VkDeviceQueueCreateInfo;
import org.lwjgl.vulkan.VkExtensionProperties;
import org.lwjgl.vulkan.VkInstance;
import org.lwjgl.vulkan.VkInstanceCreateInfo;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkQueueFamilyProperties;
import org.slf4j.Logger;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.lwjgl.vulkan.VK10.*;

/**
 * Milestone 0.1: load the Vulkan loader, create an instance, select a graphics-capable
 * physical device, and create a logical device. No swapchain or Minecraft surface yet.
 */
public final class VulkanBootstrap {
    private static final AtomicBoolean STARTED = new AtomicBoolean(false);
    private static final VulkanContext context = new VulkanContext();
    private static final Swapchain swapchainState = new Swapchain();
    private static final Renderer renderer = new Renderer(context, swapchainState, VulkanBootstrap::recreateSwapchain);
    private static final int MAX_FRAMES_IN_FLIGHT = TrianglePipeline.FRAMES;
    /** P3: free camera over a grid of cubes (run.sh --camera). Off: the original rotating cube. */
    static final boolean CAMERA_MODE = "1".equals(System.getenv("AETHERVK_CAMERA"));
    /** Cubes per side in camera mode (AETHERVK_GRID, 1..2048, default 16). */
    static final int GRID_SIZE = readGridSize();
    /** AETHERVK_NO_VSYNC=1: prefer IMMEDIATE, then MAILBOX, instead of FIFO (for frame-time measurements). */
    private static final boolean NO_VSYNC = "1".equals(System.getenv("AETHERVK_NO_VSYNC"));
    private static boolean presentModeLogged = false;
    /** AETHERVK_NO_CULL=1 (run.sh --no-cull): draw every tile, for comparison with culling. */
    private static final boolean NO_CULL = "1".equals(System.getenv("AETHERVK_NO_CULL"));
    /** Camera-mode tile culling; created in initialize(), before the first frame is recorded. */
    private static GridCulling gridCulling;

    private VulkanBootstrap() {}

    static GridCulling gridCulling() {
        return gridCulling;
    }

    /** The last frame's culling result for the per-second log, or null outside camera mode. */
    public static String cullingSummary() {
        GridCulling culling = gridCulling;
        return culling == null ? null : culling.summary();
    }

    private static int readGridSize() {
        String value = System.getenv("AETHERVK_GRID");
        if (value == null || value.isBlank()) {
            return 16;
        }
        try {
            int size = Integer.parseInt(value.trim());
            if (size >= 1 && size <= 2048) {
                return size;
            }
        } catch (NumberFormatException ignored) {
            // Fall through to the error below.
        }
        throw new IllegalArgumentException("AETHERVK_GRID must be an integer from 1 to 2048; got '" + value + "'.");
    }

    /** FIFO unless AETHERVK_NO_VSYNC=1 asks for IMMEDIATE (or MAILBOX) and the surface supports it. */
    private static int choosePresentMode(Logger logger, MemoryStack stack) {
        if (!NO_VSYNC) {
            return KHRSurface.VK_PRESENT_MODE_FIFO_KHR;
        }
        IntBuffer count = stack.mallocInt(1);
        checkVk(KHRSurface.vkGetPhysicalDeviceSurfacePresentModesKHR(context.physicalDevice, context.surface, count, null),
                "vkGetPhysicalDeviceSurfacePresentModesKHR(count)");
        IntBuffer modes = stack.mallocInt(count.get(0));
        checkVk(KHRSurface.vkGetPhysicalDeviceSurfacePresentModesKHR(context.physicalDevice, context.surface, count, modes),
                "vkGetPhysicalDeviceSurfacePresentModesKHR");
        boolean immediate = false;
        boolean mailbox = false;
        StringBuilder names = new StringBuilder();
        for (int i = 0; i < count.get(0); i++) {
            int mode = modes.get(i);
            immediate |= mode == KHRSurface.VK_PRESENT_MODE_IMMEDIATE_KHR;
            mailbox |= mode == KHRSurface.VK_PRESENT_MODE_MAILBOX_KHR;
            names.append(names.length() == 0 ? "" : ", ").append(presentModeName(mode));
        }
        int chosen = immediate ? KHRSurface.VK_PRESENT_MODE_IMMEDIATE_KHR
                : mailbox ? KHRSurface.VK_PRESENT_MODE_MAILBOX_KHR
                : KHRSurface.VK_PRESENT_MODE_FIFO_KHR;
        if (!presentModeLogged) {
            logger.info("[AetherVK] No-vsync requested: surface present modes [{}]; using {}.", names, presentModeName(chosen));
            presentModeLogged = true;
        }
        return chosen;
    }

    private static String presentModeName(int mode) {
        return switch (mode) {
            case KHRSurface.VK_PRESENT_MODE_IMMEDIATE_KHR -> "IMMEDIATE";
            case KHRSurface.VK_PRESENT_MODE_MAILBOX_KHR -> "MAILBOX";
            case KHRSurface.VK_PRESENT_MODE_FIFO_KHR -> "FIFO";
            case KHRSurface.VK_PRESENT_MODE_FIFO_RELAXED_KHR -> "FIFO_RELAXED";
            default -> "mode " + mode;
        };
    }

    /** The GLFW test window, or 0 when it does not exist (FreeCamera reads keyboard and mouse from it). */
    static long window() {
        return context.window;
    }

    public static void initialize(Logger logger) {
        if (!STARTED.compareAndSet(false, true)) {
            return;
        }
        if (CAMERA_MODE) {
            TrianglePipeline.setVertexResource("/assets/aethervk/shaders/grid.vert.spv");
            TrianglePipeline.setVertexConstant(GRID_SIZE);
            gridCulling = new GridCulling(GRID_SIZE, !NO_CULL);
            logger.info("[AetherVK] Camera mode: {} cubes on a {}x{} grid, {}x{} cubes per tile, culling {}.",
                    (long) GRID_SIZE * GRID_SIZE, GRID_SIZE, GRID_SIZE, GridCulling.TILE, GridCulling.TILE,
                    NO_CULL ? "off" : "on");
        }

        try {
            configureMacLoader(logger);
            try {
    VK.getFunctionProvider();
    logger.info("[AetherVK] LWJGL Vulkan binding was already initialized.");
} catch (IllegalStateException notInitialized) {
    VK.create();
}
            logger.info("[AetherVK] LWJGL Vulkan binding loaded.");

            try (MemoryStack stack = MemoryStack.stackPush()) {
                Set<String> instanceExtensions = enumerateInstanceExtensions(stack);
                boolean portabilityEnumeration = instanceExtensions.contains(
                        KHRPortabilityEnumeration.VK_KHR_PORTABILITY_ENUMERATION_EXTENSION_NAME);
                boolean getPhysProps2 = instanceExtensions.contains(
        org.lwjgl.vulkan.KHRGetPhysicalDeviceProperties2.VK_KHR_GET_PHYSICAL_DEVICE_PROPERTIES_2_EXTENSION_NAME);
                VkApplicationInfo appInfo = VkApplicationInfo.calloc(stack)
                        .sType$Default()
                        .pApplicationName(stack.UTF8("AetherVK"))
                        .applicationVersion(VK_MAKE_VERSION(0, 1, 0))
                        .pEngineName(stack.UTF8("AetherVK Vulkan Backend"))
                        .engineVersion(VK_MAKE_VERSION(0, 1, 0))
                        .apiVersion(VK_API_VERSION_1_0);

                VkInstanceCreateInfo createInfo = VkInstanceCreateInfo.calloc(stack)
                        .sType$Default()
                        .pApplicationInfo(appInfo);

         if (!GLFWVulkan.glfwVulkanSupported()) {
    throw new IllegalStateException("GLFW reports that Vulkan is not supported.");
}

PointerBuffer glfwExtensions = GLFWVulkan.glfwGetRequiredInstanceExtensions();

if (glfwExtensions == null) {
    throw new IllegalStateException("GLFW returned no required Vulkan extensions.");
}

int extensionCount = glfwExtensions.remaining()
        + (portabilityEnumeration ? 1 : 0)
        + (getPhysProps2 ? 1 : 0);

PointerBuffer enabledExtensions = stack.mallocPointer(extensionCount);

for (int i = 0; i < glfwExtensions.remaining(); i++) {
    enabledExtensions.put(glfwExtensions.get(glfwExtensions.position() + i));
}

if (portabilityEnumeration) {
    enabledExtensions.put(stack.UTF8(
            KHRPortabilityEnumeration.VK_KHR_PORTABILITY_ENUMERATION_EXTENSION_NAME));

    createInfo.flags(
            KHRPortabilityEnumeration.VK_INSTANCE_CREATE_ENUMERATE_PORTABILITY_BIT_KHR);

    logger.info("[AetherVK] Enabled VK_KHR_portability_enumeration.");
}
if (getPhysProps2) {
    enabledExtensions.put(stack.UTF8(
            org.lwjgl.vulkan.KHRGetPhysicalDeviceProperties2.VK_KHR_GET_PHYSICAL_DEVICE_PROPERTIES_2_EXTENSION_NAME));
    logger.info("[AetherVK] Enabled VK_KHR_get_physical_device_properties2.");
}
enabledExtensions.flip();
createInfo.ppEnabledExtensionNames(enabledExtensions);

logger.info("[AetherVK] GLFW Vulkan surface extensions enabled.");

                PointerBuffer instanceOut = stack.mallocPointer(1);
                int createResult = vkCreateInstance(createInfo, null, instanceOut);
                checkVk(createResult, "vkCreateInstance");
                context.instance = new VkInstance(instanceOut.get(0), createInfo);
                GLFW.glfwDefaultWindowHints();
                GLFW.glfwWindowHint(GLFW.GLFW_CLIENT_API, GLFW.GLFW_NO_API);
                GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, GLFW.GLFW_TRUE);

                context.window = GLFW.glfwCreateWindow(
                        640, 480, "AetherVK Vulkan Test", 0L, 0L
                );

                if (context.window == 0L) {
                    throw new IllegalStateException(
                            "Could not create the GLFW Vulkan test window."
                    );
                }

                logger.info("[AetherVK] Visible GLFW_NO_API test window created.");

                LongBuffer surfaceOut = stack.mallocLong(1);
                int surfaceResult = GLFWVulkan.glfwCreateWindowSurface(
                        context.instance, context.window, null, surfaceOut
                );

                checkVk(surfaceResult, "glfwCreateWindowSurface");
                context.surface = surfaceOut.get(0);
                logger.info("[AetherVK] Vulkan test surface created.");
                logger.info("[AetherVK] Vulkan instance created.");

                createLogicalDevice(logger, stack);
                createSwapchain(logger, stack);
                createImageViews(logger, stack);
                DepthBuffer.create(context.logicalDevice, context.physicalDevice, swapchainState.width, swapchainState.height,
                        swapchainState.images.length);
                createRenderPassAndFramebuffers(logger, stack);
                TrianglePipeline.create(logger, context.logicalDevice, context.physicalDevice, renderer.renderPass, swapchainState.width, swapchainState.height, context.graphicsQueue, context.graphicsQueueFamily);
                createCommandPoolAndBuffers(logger, stack);
                renderAndPresentTestFrame(logger, stack);

                refreshLogger = logger;
                refreshCallback = org.lwjgl.glfw.GLFWWindowRefreshCallback.create(
                        window -> drawFrame(refreshLogger));
                GLFW.glfwSetWindowRefreshCallback(context.window, refreshCallback);
                logger.info("[AetherVK] Window refresh callback registered.");
            }
        } catch (Throwable error) {
            logger.error("[AetherVK] Vulkan bootstrap failed. Minecraft will continue using its normal renderer.", error);
            destroyQuietly(logger);
        }
    }

    private static String envOrUnset(String name) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? "<not set>" : value;
    }

    private static void configureMacLoader(Logger logger) {
        String os = System.getProperty("os.name", "").toLowerCase();
        if (!os.contains("mac")) {
            return;
        }

        logger.info("[AetherVK] Environment: VULKAN_SDK={}, VK_DRIVER_FILES={}, VK_ICD_FILENAMES={}",
                envOrUnset("VULKAN_SDK"), envOrUnset("VK_DRIVER_FILES"), envOrUnset("VK_ICD_FILENAMES"));

        // Prefer the Vulkan SDK loader when VULKAN_SDK is configured. On Apple Silicon,
        // a current SDK can expose the KosmicKrisp Vulkan-on-Metal driver.
        String sdk = System.getenv("VULKAN_SDK");
        if (sdk != null && !sdk.isBlank()) {
            Path loader = Path.of(sdk, "lib", "libvulkan.1.dylib");
            if (Files.isRegularFile(loader)) {
                Configuration.VULKAN_LIBRARY_NAME.set(loader.toAbsolutePath().toString());
                logger.info("[AetherVK] Using Vulkan SDK loader at {}", loader);
                return;
            }
        }

        String override = System.getProperty("aethervk.vulkanLibrary");
        if (override != null && !override.isBlank()) {
            Configuration.VULKAN_LIBRARY_NAME.set(override);
            logger.info("[AetherVK] Using configured Vulkan loader: {}", override);
        } else {
            logger.warn("[AetherVK] VULKAN_SDK is not configured. LWJGL will use its default macOS Vulkan native provider.");
            logger.warn("[AetherVK] For Apple Silicon development, install the current Vulkan SDK and use its KosmicKrisp driver when available.");
        }
    }

    /** Logging only: driver identity via VK_KHR_driver_properties. Never affects device selection. */
    private static void logDriverProperties(Logger logger, MemoryStack stack, VkPhysicalDevice device,
                                            VkPhysicalDeviceProperties properties, int index) {
        // Own stack frame: enumerateDeviceExtensions allocates ~40 KB; popping it here keeps the caller's stack free.
        try (MemoryStack frame = MemoryStack.stackPush()) {
            stack = frame;
            if (!context.instance.getCapabilities().VK_KHR_get_physical_device_properties2) {
                logger.info("[AetherVK] Driver[{}]: properties2 not enabled on instance; driver identity unavailable.", index);
                return;
            }
            if (!enumerateDeviceExtensions(device, stack).contains("VK_KHR_driver_properties")) {
                logger.info("[AetherVK] Driver[{}]: VK_KHR_driver_properties not advertised by device; driver identity unavailable.", index);
                return;
            }
            org.lwjgl.vulkan.VkPhysicalDeviceDriverProperties driver =
                    org.lwjgl.vulkan.VkPhysicalDeviceDriverProperties.calloc(stack).sType$Default();
            org.lwjgl.vulkan.VkPhysicalDeviceProperties2 props2 =
                    org.lwjgl.vulkan.VkPhysicalDeviceProperties2.calloc(stack).sType$Default().pNext(driver.address());
            org.lwjgl.vulkan.KHRGetPhysicalDeviceProperties2.vkGetPhysicalDeviceProperties2KHR(device, props2);
            logger.info("[AetherVK] Driver[{}]: driverID={}, driverName='{}', driverInfo='{}', driverVersion=0x{}, apiVersion={}.{}.{}",
                    index, driver.driverID(), driver.driverNameString(), driver.driverInfoString(),
                    Integer.toHexString(properties.driverVersion()),
                    VK_VERSION_MAJOR(properties.apiVersion()), VK_VERSION_MINOR(properties.apiVersion()),
                    VK_VERSION_PATCH(properties.apiVersion()));
        } catch (Throwable error) {
            logger.warn("[AetherVK] Driver[{}]: could not query driver properties: {}", index, error.toString());
        }
    }

    private static Set<String> enumerateInstanceExtensions(MemoryStack stack) {
        IntBuffer count = stack.ints(0);
        checkVk(vkEnumerateInstanceExtensionProperties((ByteBuffer) null, count, null),
                "vkEnumerateInstanceExtensionProperties(count)");
        VkExtensionProperties.Buffer properties = VkExtensionProperties.malloc(count.get(0), stack);
        checkVk(vkEnumerateInstanceExtensionProperties((ByteBuffer) null, count, properties),
                "vkEnumerateInstanceExtensionProperties(data)");

        Set<String> names = new HashSet<>();
        for (int i = 0; i < properties.capacity(); i++) {
            names.add(properties.get(i).extensionNameString());
        }
        return names;
    }

    private static void createLogicalDevice(Logger logger, MemoryStack stack) {
        IntBuffer physicalCount = stack.ints(0);
        checkVk(vkEnumeratePhysicalDevices(context.instance, physicalCount, null),
                "vkEnumeratePhysicalDevices(count)");
        if (physicalCount.get(0) == 0) {
            throw new IllegalStateException("Vulkan loader reported zero physical devices.");
        }

        PointerBuffer physicalHandles = stack.mallocPointer(physicalCount.get(0));
        checkVk(vkEnumeratePhysicalDevices(context.instance, physicalCount, physicalHandles),
                "vkEnumeratePhysicalDevices(data)");

        List<DeviceCandidate> candidates = new ArrayList<>();
        for (int i = 0; i < physicalHandles.capacity(); i++) {
            VkPhysicalDevice candidateDevice = new VkPhysicalDevice(physicalHandles.get(i), context.instance);
            VkPhysicalDeviceProperties properties = VkPhysicalDeviceProperties.malloc(stack);
            vkGetPhysicalDeviceProperties(candidateDevice, properties);

            int queueFamilyIndex = findPresentGraphicsQueue(candidateDevice, stack);
            String name = properties.deviceNameString();
            logger.info("[AetherVK] Vulkan device: {} (type={}, graphicsQueue={})",
                    name, deviceTypeName(properties.deviceType()), queueFamilyIndex);
            logDriverProperties(logger, stack, candidateDevice, properties, i);
            if (queueFamilyIndex >= 0) {
                candidates.add(new DeviceCandidate(candidateDevice, name, queueFamilyIndex, properties.deviceType()));
            }
        }

        if (candidates.isEmpty()) {
            throw new IllegalStateException("No Vulkan physical device exposes a graphics queue.");
        }

        // Prefer discrete > integrated > virtual > other > CPU (e.g. llvmpipe on Linux). Stable for ties.
        DeviceCandidate selected = candidates.get(0);
        for (DeviceCandidate candidate : candidates) {
            if (deviceTypeScore(candidate.type()) > deviceTypeScore(selected.type())) {
                selected = candidate;
            }
        }
        logger.info("[AetherVK] Selected device: '{}' ({}) out of {} candidate(s) with a graphics queue.",
                selected.name(), deviceTypeName(selected.type()), candidates.size());
        Set<String> deviceExtensions = enumerateDeviceExtensions(selected.device(), stack);
        List<String> enabledNames = new ArrayList<>();
        if (!deviceExtensions.contains("VK_KHR_swapchain")) {
            throw new IllegalStateException("Selected Vulkan device does not support VK_KHR_swapchain.");
        }
        enabledNames.add("VK_KHR_swapchain");
        logger.info("[AetherVK] Enabled VK_KHR_swapchain.");

        // Vulkan portability implementations require this extension to be enabled when advertised.
        if (deviceExtensions.contains("VK_KHR_portability_subset")) {
            enabledNames.add("VK_KHR_portability_subset");
            logger.info("[AetherVK] Enabled VK_KHR_portability_subset.");
        }

        VkDeviceQueueCreateInfo.Buffer queueInfos = VkDeviceQueueCreateInfo.calloc(1, stack);
        queueInfos.get(0)
                .sType$Default()
                .queueFamilyIndex(selected.graphicsQueueFamily())
                .pQueuePriorities(stack.floats(1.0f));

        VkDeviceCreateInfo deviceInfo = VkDeviceCreateInfo.calloc(stack)
                .sType$Default()
                .pQueueCreateInfos(queueInfos);

        if (!enabledNames.isEmpty()) {
            PointerBuffer extensionPointers = stack.mallocPointer(enabledNames.size());
            for (String name : enabledNames) {
                extensionPointers.put(stack.UTF8(name));
            }
            extensionPointers.flip();
            deviceInfo.ppEnabledExtensionNames(extensionPointers);
        }

        PointerBuffer deviceOut = stack.mallocPointer(1);
        checkVk(vkCreateDevice(selected.device(), deviceInfo, null, deviceOut), "vkCreateDevice");
        context.logicalDevice = new VkDevice(deviceOut.get(0), selected.device(), deviceInfo);
        context.physicalDevice = selected.device();
        context.graphicsQueueFamily = selected.graphicsQueueFamily();
        PointerBuffer queueOut = stack.mallocPointer(1);
        vkGetDeviceQueue(context.logicalDevice, context.graphicsQueueFamily, 0, queueOut);
        context.graphicsQueue = new VkQueue(queueOut.get(0), context.logicalDevice);
        logger.info("[AetherVK] Graphics/present queue retrieved successfully.");

        logger.info("[AetherVK] Logical device created successfully on '{}'.", selected.name());
        logger.info("[AetherVK] Bootstrap milestone 0.1 complete. Swapchain, rendering bridge and shader packs are not implemented yet.");
    }


    private static void createSwapchain(Logger logger, MemoryStack stack) {
        VkSurfaceCapabilitiesKHR capabilities =
                VkSurfaceCapabilitiesKHR.malloc(stack);

        checkVk(
                KHRSurface.vkGetPhysicalDeviceSurfaceCapabilitiesKHR(
                        context.physicalDevice, context.surface, capabilities),
                "vkGetPhysicalDeviceSurfaceCapabilitiesKHR"
        );

        if ((capabilities.supportedUsageFlags() & VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT) == 0) {
            throw new IllegalStateException(
                    "Surface does not support color-attachment swapchain images."
            );
        }
        IntBuffer formatCount = stack.ints(0);
        checkVk(
                KHRSurface.vkGetPhysicalDeviceSurfaceFormatsKHR(
                        context.physicalDevice, context.surface, formatCount, null),
                "vkGetPhysicalDeviceSurfaceFormatsKHR(count)"
        );

        if (formatCount.get(0) == 0) {
            throw new IllegalStateException("Surface exposes no swapchain formats.");
        }

        VkSurfaceFormatKHR.Buffer formats =
                VkSurfaceFormatKHR.malloc(formatCount.get(0), stack);

        checkVk(
                KHRSurface.vkGetPhysicalDeviceSurfaceFormatsKHR(
                        context.physicalDevice, context.surface, formatCount, formats),
                "vkGetPhysicalDeviceSurfaceFormatsKHR(data)"
        );

        VkSurfaceFormatKHR selectedFormat = formats.get(0);
        for (int i = 0; i < formats.capacity(); i++) {
            VkSurfaceFormatKHR f = formats.get(i);
            logger.info("[AetherVK] Available surface format[{}]: format={}, colorSpace={}", i, f.format(), f.colorSpace());
        }
        for (int i = 0; i < formats.capacity(); i++) {
            VkSurfaceFormatKHR candidate = formats.get(i);
            if (candidate.format() == VK_FORMAT_B8G8R8A8_SRGB
                    && candidate.colorSpace() == KHRSurface.VK_COLOR_SPACE_SRGB_NONLINEAR_KHR) {
                selectedFormat = candidate;
                break;
            }
        }
        if ("1".equals(System.getenv("AETHERVK_RESIZE_TEST")) && swapchainState.format != 0) {
            int alternateFormat = swapchainState.format == VK_FORMAT_B8G8R8A8_SRGB
                    ? VK_FORMAT_B8G8R8A8_UNORM : VK_FORMAT_B8G8R8A8_SRGB;
            boolean foundAlternate = false;
            for (int i = 0; i < formats.capacity(); i++) {
                VkSurfaceFormatKHR candidate = formats.get(i);
                if (candidate.format() == alternateFormat
                        && candidate.colorSpace() == selectedFormat.colorSpace()) {
                    selectedFormat = candidate;
                    foundAlternate = true;
                    break;
                }
            }
            if (foundAlternate) {
                logger.info("[AetherVK] Resize test selected alternate supported surface format={}", alternateFormat);
            } else {
                logger.warn("[AetherVK] Resize test could not find alternate surface format {}; keeping format={}",
                        alternateFormat, selectedFormat.format());
            }
        }

        int imageCount = capabilities.minImageCount() + 1;
        if (capabilities.maxImageCount() > 0
                && imageCount > capabilities.maxImageCount()) {
            imageCount = capabilities.maxImageCount();
        }

        VkExtent2D extent = VkExtent2D.malloc(stack);
        int currentWidth = capabilities.currentExtent().width();
        int currentHeight = capabilities.currentExtent().height();

        if (currentWidth != -1 && currentHeight != -1) {
            extent.set(currentWidth, currentHeight);
        } else {
            IntBuffer width = stack.ints(0);
            IntBuffer height = stack.ints(0);
            GLFW.glfwGetFramebufferSize(context.window, width, height);

            int actualWidth = Math.max(
                    capabilities.minImageExtent().width(),
                    Math.min(capabilities.maxImageExtent().width(), width.get(0))
            );
            int actualHeight = Math.max(
                    capabilities.minImageExtent().height(),
                    Math.min(capabilities.maxImageExtent().height(), height.get(0))
            );
            extent.set(actualWidth, actualHeight);
        }

        if (extent.width() <= 0 || extent.height() <= 0) {
            throw new IllegalStateException("Swapchain extent is zero-sized.");
        }

        int supportedAlpha = capabilities.supportedCompositeAlpha();
        int compositeAlpha = KHRSurface.VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR;
        int[] alphaOptions = {
                KHRSurface.VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR,
                KHRSurface.VK_COMPOSITE_ALPHA_PRE_MULTIPLIED_BIT_KHR,
                KHRSurface.VK_COMPOSITE_ALPHA_POST_MULTIPLIED_BIT_KHR,
                KHRSurface.VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR
        };

        boolean alphaFound = false;
        for (int option : alphaOptions) {
            if ((supportedAlpha & option) != 0) {
                compositeAlpha = option;
                alphaFound = true;
                break;
            }
        }

        logger.info("[AetherVK] Selected compositeAlpha=0x{}", Integer.toHexString(compositeAlpha));

        if (!alphaFound) {
            throw new IllegalStateException("Surface exposes no supported composite alpha mode.");
        }

        VkSwapchainCreateInfoKHR createInfo =
                VkSwapchainCreateInfoKHR.calloc(stack)
                        .sType$Default()
                        .surface(context.surface)
                        .minImageCount(imageCount)
                        .imageFormat(selectedFormat.format())
                        .imageColorSpace(selectedFormat.colorSpace())
                        .imageExtent(extent)
                        .imageArrayLayers(1)
                        .imageUsage(VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT) 
                        .imageSharingMode(VK_SHARING_MODE_EXCLUSIVE)
                        .preTransform(capabilities.currentTransform())
                        .compositeAlpha(compositeAlpha)
                        .presentMode(choosePresentMode(logger, stack))
                        .clipped(true)
                        .oldSwapchain(VK_NULL_HANDLE);

        LongBuffer swapchainOut = stack.mallocLong(1);
        checkVk(
                org.lwjgl.vulkan.KHRSwapchain.vkCreateSwapchainKHR(
                        context.logicalDevice, createInfo, null, swapchainOut),
                "vkCreateSwapchainKHR"
        );
        swapchainState.handle = swapchainOut.get(0);
        swapchainState.format = selectedFormat.format();
        swapchainState.width = extent.width();
        swapchainState.height = extent.height();

logger.info("[AetherVK] Selected swapchain format={}", selectedFormat.format());
logger.info("[AetherVK] Selected color space={}", selectedFormat.colorSpace());
        IntBuffer actualImageCount = stack.ints(0);
        checkVk(
                org.lwjgl.vulkan.KHRSwapchain.vkGetSwapchainImagesKHR(
                        context.logicalDevice, swapchainState.handle, actualImageCount, null),
                "vkGetSwapchainImagesKHR(count)"
        );

        LongBuffer images = stack.mallocLong(actualImageCount.get(0));
        checkVk(
                org.lwjgl.vulkan.KHRSwapchain.vkGetSwapchainImagesKHR(
                        context.logicalDevice, swapchainState.handle, actualImageCount, images),
                "vkGetSwapchainImagesKHR(data)"
        );

        swapchainState.images = new long[actualImageCount.get(0)];
        for (int i = 0; i < swapchainState.images.length; i++) {
            swapchainState.images[i] = images.get(i);
        }

        logger.info(
                "[AetherVK] Swapchain created: {}x{}, format={}, images={}.",
                extent.width(), extent.height(),
                selectedFormat.format(), swapchainState.images.length
        );
    }


    private static void createImageViews(Logger logger, MemoryStack stack) {
        if (swapchainState.images.length == 0) {
            throw new IllegalStateException("Cannot create image views: swapchain has no images.");
        }

        swapchainState.imageViews = new long[swapchainState.images.length];

        for (int i = 0; i < swapchainState.images.length; i++) {
            VkImageViewCreateInfo viewInfo =
                    VkImageViewCreateInfo.calloc(stack)
                            .sType$Default()
                            .image(swapchainState.images[i])
                            .viewType(VK_IMAGE_VIEW_TYPE_2D)
                            .format(swapchainState.format)
                            .components(components -> components.set(
                                    VK_COMPONENT_SWIZZLE_IDENTITY,
                                    VK_COMPONENT_SWIZZLE_IDENTITY,
                                    VK_COMPONENT_SWIZZLE_IDENTITY,
                                    VK_COMPONENT_SWIZZLE_IDENTITY
                            ))
                            .subresourceRange(range -> range
                                    .aspectMask(VK_IMAGE_ASPECT_COLOR_BIT)
                                    .baseMipLevel(0)
                                    .levelCount(1)
                                    .baseArrayLayer(0)
                                    .layerCount(1)
                            );

            LongBuffer viewOut = stack.mallocLong(1);
            checkVk(
                    vkCreateImageView(context.logicalDevice, viewInfo, null, viewOut),
                    "vkCreateImageView[" + i + "]"
            );

            swapchainState.imageViews[i] = viewOut.get(0);
        }

        logger.info("[AetherVK] Created {} swapchain image views successfully.", swapchainState.imageViews.length);
    }

    private static void createRenderPassAndFramebuffers(Logger logger, MemoryStack stack) {
        if (swapchainState.imageViews.length == 0) {
            throw new IllegalStateException(
                    "Cannot create render pass: no swapchain image views exist."
            );
        }

        VkAttachmentDescription.Buffer colorAttachment =
                VkAttachmentDescription.calloc(2, stack);

        colorAttachment.get(0)
                .format(swapchainState.format)
                .samples(VK_SAMPLE_COUNT_1_BIT)
                .loadOp(VK_ATTACHMENT_LOAD_OP_CLEAR)
                .storeOp(VK_ATTACHMENT_STORE_OP_STORE)
                .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE)
                .stencilStoreOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
                .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED)
                .finalLayout(org.lwjgl.vulkan.KHRSwapchain.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR);

        colorAttachment.get(1)
                .format(DepthBuffer.FORMAT)
                .samples(VK_SAMPLE_COUNT_1_BIT)
                .loadOp(VK_ATTACHMENT_LOAD_OP_CLEAR)
                .storeOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
                .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE)
                .stencilStoreOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
                .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED)
                .finalLayout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);

        VkAttachmentReference depthReference = VkAttachmentReference.calloc(stack)
                .attachment(1)
                .layout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);

        VkAttachmentReference.Buffer colorReference =
                VkAttachmentReference.calloc(1, stack);

        colorReference.get(0)
                .attachment(0)
                .layout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);

        VkSubpassDescription.Buffer subpasses =
                VkSubpassDescription.calloc(1, stack);

        subpasses.get(0)
                .pipelineBindPoint(VK_PIPELINE_BIND_POINT_GRAPHICS)
                .colorAttachmentCount(1)
                .pColorAttachments(colorReference)
                .pDepthStencilAttachment(depthReference);
        org.lwjgl.vulkan.VkSubpassDependency.Buffer dependency =
        org.lwjgl.vulkan.VkSubpassDependency.calloc(1, stack);
dependency.get(0)
        .srcSubpass(VK_SUBPASS_EXTERNAL)
        .dstSubpass(0)
        // Depth: the previous frame's late-test writes must finish before this frame clears depth (WAW).
        .srcStageMask(VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT
                | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT)
        .srcAccessMask(VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT)
        .dstStageMask(VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT
                | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT)
        .dstAccessMask(VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT);
        VkRenderPassCreateInfo renderPassInfo =
                VkRenderPassCreateInfo.calloc(stack)
                        .sType$Default()
                        .pAttachments(colorAttachment)
                        .pSubpasses(subpasses)
                        .pDependencies(dependency);
        LongBuffer renderPassOut = stack.mallocLong(1);

        checkVk(
                vkCreateRenderPass(context.logicalDevice, renderPassInfo, null, renderPassOut),
                "vkCreateRenderPass"
        );

        renderer.renderPass = renderPassOut.get(0);
        logger.info("[AetherVK] Render pass created successfully for format {}.", swapchainState.format);

        createFramebuffers(logger, stack);
    }

    private static void createFramebuffers(Logger logger, MemoryStack stack) {
        if (swapchainState.imageViews.length == 0 || DepthBuffer.count() != swapchainState.imageViews.length) {
            throw new IllegalStateException("Framebuffer attachments do not match swapchain images.");
        }
        renderer.framebuffers = new long[swapchainState.imageViews.length];

        for (int i = 0; i < swapchainState.imageViews.length; i++) {
            VkFramebufferCreateInfo framebufferInfo =
                    VkFramebufferCreateInfo.calloc(stack)
                            .sType$Default()
                            .renderPass(renderer.renderPass)
                            .pAttachments(stack.longs(swapchainState.imageViews[i], DepthBuffer.view(i)))
                            .width(swapchainState.width)
                            .height(swapchainState.height)
                            .layers(1);

            LongBuffer framebufferOut = stack.mallocLong(1);

            checkVk(
                    vkCreateFramebuffer(
                            context.logicalDevice, framebufferInfo, null, framebufferOut
                    ),
                    "vkCreateFramebuffer[" + i + "]"
            );

            renderer.framebuffers[i] = framebufferOut.get(0);
        }

        logger.info(
                "[AetherVK] Created {} framebuffers at {}x{}.",
                renderer.framebuffers.length, swapchainState.width, swapchainState.height
        );
    }

    private static void createCommandPoolAndBuffers(Logger logger, MemoryStack stack) {
        if (swapchainState.images.length == 0) {
            throw new IllegalStateException("Cannot allocate command buffers: swapchain has no images.");
        }

        VkCommandPoolCreateInfo poolInfo = VkCommandPoolCreateInfo.calloc(stack)
                .sType$Default()
                .flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT)
                .queueFamilyIndex(context.graphicsQueueFamily);

        LongBuffer poolOut = stack.mallocLong(1);
        checkVk(
                vkCreateCommandPool(context.logicalDevice, poolInfo, null, poolOut),
                "vkCreateCommandPool"
        );
        renderer.commandPool = poolOut.get(0);

        VkCommandBufferAllocateInfo allocationInfo = VkCommandBufferAllocateInfo.calloc(stack)
                .sType$Default()
                .commandPool(renderer.commandPool)
                .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                .commandBufferCount(MAX_FRAMES_IN_FLIGHT);

        PointerBuffer commandBufferOut = stack.mallocPointer(MAX_FRAMES_IN_FLIGHT);
        checkVk(
                vkAllocateCommandBuffers(context.logicalDevice, allocationInfo, commandBufferOut),
                "vkAllocateCommandBuffers"
        );

        renderer.frameContexts = new FrameContext[MAX_FRAMES_IN_FLIGHT];
        for (int i = 0; i < renderer.frameContexts.length; i++) {
            renderer.frameContexts[i] = new FrameContext(
                    new VkCommandBuffer(commandBufferOut.get(i), context.logicalDevice));
        }

        logger.info(
                "[AetherVK] Command pool created and {} primary command buffers allocated.",
                renderer.frameContexts.length
        );
    }


    private static void createSyncObjects(Logger logger, MemoryStack stack) {
        VkSemaphoreCreateInfo semaphoreInfo = VkSemaphoreCreateInfo.calloc(stack).sType$Default();
        VkFenceCreateInfo fenceInfo = VkFenceCreateInfo.calloc(stack)
                .sType$Default()
                .flags(VK_FENCE_CREATE_SIGNALED_BIT);
        LongBuffer out = stack.mallocLong(1);

        if (renderer.frameContexts.length != MAX_FRAMES_IN_FLIGHT) {
            throw new IllegalStateException("Frame contexts must exist before creating sync objects.");
        }
        for (int i = 0; i < MAX_FRAMES_IN_FLIGHT; i++) {
            checkVk(vkCreateSemaphore(context.logicalDevice, semaphoreInfo, null, out),
                    "vkCreateSemaphore(image available)");
            renderer.frameContexts[i].imageAvailableSemaphore = out.get(0);
            checkVk(vkCreateFence(context.logicalDevice, fenceInfo, null, out),
                    "vkCreateFence(in flight)");
            renderer.frameContexts[i].inFlightFence = out.get(0);
        }
        createRenderFinishedSemaphores(stack);
        renderer.currentFrame = 0;
        logger.info("[AetherVK] Sync objects created for {} frames in flight.", MAX_FRAMES_IN_FLIGHT);
    }

    private static void createRenderFinishedSemaphores(MemoryStack stack) {
        VkSemaphoreCreateInfo semaphoreInfo = VkSemaphoreCreateInfo.calloc(stack).sType$Default();
        LongBuffer out = stack.mallocLong(1);
        swapchainState.renderFinishedSemaphores = new long[swapchainState.images.length];
        for (int i = 0; i < swapchainState.renderFinishedSemaphores.length; i++) {
            checkVk(vkCreateSemaphore(context.logicalDevice, semaphoreInfo, null, out),
                    "vkCreateSemaphore(render finished)");
            swapchainState.renderFinishedSemaphores[i] = out.get(0);
        }
    }

    private static void destroyRenderFinishedSemaphores() {
        for (long s : swapchainState.renderFinishedSemaphores) {
            if (s != 0L) {
                vkDestroySemaphore(context.logicalDevice, s, null);
            }
        }
        swapchainState.renderFinishedSemaphores = new long[0];
    }

    private static void renderAndPresentTestFrame(Logger logger, MemoryStack stack) {

        if (renderer.frameContexts.length == 0 || context.graphicsQueue == null ||
                swapchainState.handle == 0L || renderer.renderPass == 0L) {
            throw new IllegalStateException("Vulkan rendering resources unavailable.");
        }

        createSyncObjects(logger, stack);
        // The fence is created signaled (for drawFrame); this first frame needs it unsignaled.
        checkVk(vkResetFences(context.logicalDevice, stack.longs(renderer.frameContexts[0].inFlightFence)), "vkResetFences(test frame)");

        IntBuffer imageIndex = stack.mallocInt(1);

        int acquireResult = org.lwjgl.vulkan.KHRSwapchain.vkAcquireNextImageKHR(
                context.logicalDevice,
                swapchainState.handle,
                -1L,
                renderer.frameContexts[0].imageAvailableSemaphore,
                0L,
                imageIndex
        );

        if (acquireResult != VK_SUCCESS &&
                acquireResult != org.lwjgl.vulkan.KHRSwapchain.VK_SUBOPTIMAL_KHR) {
            throw new IllegalStateException(
                    "vkAcquireNextImageKHR failed with VkResult=" + acquireResult
            );
        }
        if (acquireResult == org.lwjgl.vulkan.KHRSwapchain.VK_SUBOPTIMAL_KHR) {
            renderer.needRecreate = true;
        }

        int index = imageIndex.get(0);

        if (index < 0 || index >= renderer.framebuffers.length) {
            throw new IllegalStateException("Acquired swapchain image index is invalid.");
        }

        VkCommandBuffer commandBuffer = renderer.frameContexts[0].commandBuffer;

        VkCommandBufferBeginInfo beginInfo =
                VkCommandBufferBeginInfo.calloc(stack).sType$Default();

        checkVk(
                vkBeginCommandBuffer(commandBuffer, beginInfo),
                "vkBeginCommandBuffer(render)"
        );

        org.lwjgl.vulkan.VkClearValue.Buffer clearValues =
                org.lwjgl.vulkan.VkClearValue.calloc(2, stack);

        clearValues.get(0).color()
                .float32(0, 1.0f)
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
                        .renderPass(renderer.renderPass)
                        .framebuffer(renderer.framebuffers[index])
                        .renderArea(renderArea)
                        .pClearValues(clearValues);

        vkCmdBeginRenderPass(
                commandBuffer,
                renderBeginInfo,
                VK_SUBPASS_CONTENTS_INLINE
        );
        TrianglePipeline.record(commandBuffer);
        vkCmdEndRenderPass(commandBuffer);
        checkVk(
                vkEndCommandBuffer(commandBuffer),
                "vkEndCommandBuffer(render)"
        );

        PointerBuffer commandBufferPointers = stack.mallocPointer(1);
        commandBufferPointers.put(commandBuffer.address()).flip();

        VkSubmitInfo submitInfo = VkSubmitInfo.calloc(stack)
                .sType$Default()
                .waitSemaphoreCount(1)
                .pWaitSemaphores(stack.longs(renderer.frameContexts[0].imageAvailableSemaphore))
                .pWaitDstStageMask(stack.ints(VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT))
                .pCommandBuffers(commandBufferPointers)
                .pSignalSemaphores(stack.longs(swapchainState.renderFinishedSemaphores[index]));

        checkVk(
                vkQueueSubmit(context.graphicsQueue, submitInfo, renderer.frameContexts[0].inFlightFence),
                "vkQueueSubmit(render)"
        );
        checkVk(vkQueueWaitIdle(context.graphicsQueue), "vkQueueWaitIdle(before present)");
        org.lwjgl.vulkan.VkPresentInfoKHR presentInfo =
                org.lwjgl.vulkan.VkPresentInfoKHR.calloc(stack)
                        .sType$Default()
                        .pWaitSemaphores(stack.longs(swapchainState.renderFinishedSemaphores[index]))
                        .swapchainCount(1)
                        .pSwapchains(stack.longs(swapchainState.handle))
                        .pImageIndices(stack.ints(index));

        int presentResult =
                org.lwjgl.vulkan.KHRSwapchain.vkQueuePresentKHR(
                        context.graphicsQueue,
                        presentInfo
                );
        if (presentResult != VK_SUCCESS &&
                presentResult != org.lwjgl.vulkan.KHRSwapchain.VK_SUBOPTIMAL_KHR) {
            throw new IllegalStateException(
                    "vkQueuePresentKHR failed with VkResult=" + presentResult
            );
        }
        if (presentResult == org.lwjgl.vulkan.KHRSwapchain.VK_SUBOPTIMAL_KHR) {
            renderer.needRecreate = true;
        }

        checkVk(
                vkWaitForFences(
                        context.logicalDevice,
                        stack.longs(renderer.frameContexts[0].inFlightFence),
                        true,
                        -1L
                ),
                "vkWaitForFences(render)"
        );

        checkVk(vkQueueWaitIdle(context.graphicsQueue), "vkQueueWaitIdle(present)");

        logger.info("[AetherVK] First Vulkan clear frame rendered and presented successfully.");
    }

    private static int findPresentGraphicsQueue(VkPhysicalDevice device, MemoryStack stack) {
        IntBuffer count = stack.ints(0);
        vkGetPhysicalDeviceQueueFamilyProperties(device, count, null);
        if (count.get(0) == 0) return -1;

        VkQueueFamilyProperties.Buffer families =
                VkQueueFamilyProperties.malloc(count.get(0), stack);
        vkGetPhysicalDeviceQueueFamilyProperties(device, count, families);

        for (int i = 0; i < families.capacity(); i++) {
            if ((families.get(i).queueFlags() & VK_QUEUE_GRAPHICS_BIT) == 0) {
                continue;
            }

            IntBuffer presentationSupport = stack.ints(VK_FALSE);
            checkVk(
                    KHRSurface.vkGetPhysicalDeviceSurfaceSupportKHR(
                            device, i, context.surface, presentationSupport),
                    "vkGetPhysicalDeviceSurfaceSupportKHR"
            );

            if (presentationSupport.get(0) == VK_TRUE) {
                return i;
            }
        }
        return -1;
    }

    private static Set<String> enumerateDeviceExtensions(VkPhysicalDevice device, MemoryStack stack) {
        IntBuffer count = stack.ints(0);
        checkVk(vkEnumerateDeviceExtensionProperties(device, (ByteBuffer) null, count, null),
                "vkEnumerateDeviceExtensionProperties(count)");
        VkExtensionProperties.Buffer properties = VkExtensionProperties.malloc(count.get(0), stack);
        checkVk(vkEnumerateDeviceExtensionProperties(device, (ByteBuffer) null, count, properties),
                "vkEnumerateDeviceExtensionProperties(data)");
        Set<String> names = new HashSet<>();
        for (int i = 0; i < properties.capacity(); i++) {
            names.add(properties.get(i).extensionNameString());
        }
        return names;
    }

    private static int deviceTypeScore(int type) {
        return switch (type) {
            case VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU -> 4;
            case VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU -> 3;
            case VK_PHYSICAL_DEVICE_TYPE_VIRTUAL_GPU -> 2;
            case VK_PHYSICAL_DEVICE_TYPE_CPU -> 0;
            default -> 1;
        };
    }

    private static String deviceTypeName(int type) {
        return switch (type) {
            case VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU -> "discrete GPU";
            case VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU -> "integrated GPU";
            case VK_PHYSICAL_DEVICE_TYPE_VIRTUAL_GPU -> "virtual GPU";
            case VK_PHYSICAL_DEVICE_TYPE_CPU -> "CPU renderer";
            default -> "other";
        };
    }

    private static void checkVk(int result, String operation) {
        if (result != VK_SUCCESS) {
            throw new IllegalStateException(operation + " failed with VkResult=" + result);
        }
    }

    private static void recreateSwapchain(Logger logger) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer w = stack.ints(0);
            IntBuffer h = stack.ints(0);
            GLFW.glfwGetFramebufferSize(context.window, w, h);
            if (w.get(0) <= 0 || h.get(0) <= 0) {
                return;
            }

            vkDeviceWaitIdle(context.logicalDevice);
            int previousFormat = swapchainState.format;
            destroyRenderFinishedSemaphores();

            for (long fb : renderer.framebuffers) {
                if (fb != 0L) {
                    vkDestroyFramebuffer(context.logicalDevice, fb, null);
                }
            }
            renderer.framebuffers = new long[0];

            for (long view : swapchainState.imageViews) {
                if (view != 0L) {
                    vkDestroyImageView(context.logicalDevice, view, null);
                }
            }
            swapchainState.imageViews = new long[0];

            DepthBuffer.destroy(context.logicalDevice);

            if (swapchainState.handle != 0L) {
                org.lwjgl.vulkan.KHRSwapchain.vkDestroySwapchainKHR(context.logicalDevice, swapchainState.handle, null);
                swapchainState.handle = 0L;
            }
            swapchainState.images = new long[0];

            createSwapchain(logger, stack);
            createImageViews(logger, stack);
            createRenderFinishedSemaphores(stack);
            DepthBuffer.create(context.logicalDevice, context.physicalDevice, swapchainState.width, swapchainState.height,
                    swapchainState.images.length);

            if (swapchainState.format != previousFormat) {
                TrianglePipeline.destroy(context.logicalDevice);
                if (renderer.renderPass != 0L) {
                    vkDestroyRenderPass(context.logicalDevice, renderer.renderPass, null);
                    renderer.renderPass = 0L;
                }
                createRenderPassAndFramebuffers(logger, stack);
                TrianglePipeline.create(logger, context.logicalDevice, context.physicalDevice, renderer.renderPass,
                        swapchainState.width, swapchainState.height, context.graphicsQueue, context.graphicsQueueFamily);
            } else {
                createFramebuffers(logger, stack);
            }

            TrianglePipeline.setExtent(swapchainState.width, swapchainState.height);
            logger.info("[AetherVK] Swapchain recreated at {}x{}.", swapchainState.width, swapchainState.height);
        }
    }

    private static volatile boolean shuttingDown = false;

    /** Standalone only: true while the test window exists, was not asked to close, and drawing has not failed. */
    public static boolean isRunning() {
        long window = context.window;
        return STARTED.get() && !shuttingDown && !renderer.drawFailed && window != 0L
                && !GLFW.glfwWindowShouldClose(window);
    }

    /** Requests a GLFW resize for the standalone swapchain validation run. */
    public static void resizeWindowForTest(int width, int height) {
        if (context.window != 0L && width > 0 && height > 0) {
            GLFW.glfwSetWindowSize(context.window, width, height);
        }
    }

    public static void shutdown(Logger logger) {
        if (!STARTED.get() || shuttingDown) {
            return;
        }
        shuttingDown = true;
        renderer.drawFailed = true;
        logger.info("[AetherVK] Shutting down Vulkan resources.");
        destroyQuietly(logger);
        logger.info("[AetherVK] Vulkan shutdown complete.");
    }

    private static void destroyQuietly(Logger logger) {
        try {
            if (context.logicalDevice != null) {
                vkDeviceWaitIdle(context.logicalDevice);

                TrianglePipeline.destroy(context.logicalDevice);

                for (FrameContext frame : renderer.frameContexts) {
                    if (frame.inFlightFence != 0L) {
                        vkDestroyFence(context.logicalDevice, frame.inFlightFence, null);
                    }
                    if (frame.imageAvailableSemaphore != 0L) {
                        vkDestroySemaphore(context.logicalDevice, frame.imageAvailableSemaphore, null);
                    }
                }
                renderer.frameContexts = new FrameContext[0];

                destroyRenderFinishedSemaphores();

                for (int i = 0; i < renderer.framebuffers.length; i++) {
                    if (renderer.framebuffers[i] != 0L) {
                        vkDestroyFramebuffer(context.logicalDevice, renderer.framebuffers[i], null);
                    }
                }
                renderer.framebuffers = new long[0];

                DepthBuffer.destroy(context.logicalDevice);

                if (renderer.renderPass != 0L) {
                    vkDestroyRenderPass(context.logicalDevice, renderer.renderPass, null);
                    renderer.renderPass = 0L;
                }

                if (renderer.commandPool != 0L) {
                    vkDestroyCommandPool(context.logicalDevice, renderer.commandPool, null);
                    renderer.commandPool = 0L;
                    renderer.frameContexts = new FrameContext[0];
                }

                for (int i = 0; i < swapchainState.imageViews.length; i++) {
                    if (swapchainState.imageViews[i] != 0L) {
                        vkDestroyImageView(context.logicalDevice, swapchainState.imageViews[i], null);
                    }
                }
                swapchainState.imageViews = new long[0];

                if (swapchainState.handle != 0L) {
                    org.lwjgl.vulkan.KHRSwapchain.vkDestroySwapchainKHR(
                            context.logicalDevice, swapchainState.handle, null
                    );
                    swapchainState.handle = 0L;
                }
                swapchainState.images = new long[0];

                vkDestroyDevice(context.logicalDevice, null);
                context.logicalDevice = null;
            }
            if (context.surface != 0L && context.instance != null) {
                KHRSurface.vkDestroySurfaceKHR(context.instance, context.surface, null);
                context.surface = 0L;
            }
            if (context.window != 0L) {
                GLFW.glfwSetWindowRefreshCallback(context.window, null);
                if (refreshCallback != null) {
                    refreshCallback.free();
                    refreshCallback = null;
                }
                GLFW.glfwDestroyWindow(context.window);
                context.window = 0L;
            }
            if (context.instance != null) {
                vkDestroyInstance(context.instance, null);
                context.instance = null;
            }
        } catch (Throwable cleanupError) {
            logger.warn("[AetherVK] Error while cleaning up Vulkan bootstrap resources.", cleanupError);
        }
    }

    private static Logger refreshLogger;
    private static org.lwjgl.glfw.GLFWWindowRefreshCallback refreshCallback;

    public static boolean drawFrame(Logger logger) {
        return renderer.drawFrame(logger);
    }


    private record DeviceCandidate(VkPhysicalDevice device, String name, int graphicsQueueFamily, int type) {}
}
