package dev.aethervk;

import com.mojang.logging.LogUtils;
import dev.aethervk.vulkan.MinecraftFrameCapture;
import dev.aethervk.vulkan.ShaderPackInspector;
import dev.aethervk.vulkan.VulkanBootstrap;
import net.minecraft.client.Minecraft;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RenderFrameEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.GameShuttingDownEvent;
import org.slf4j.Logger;

@Mod(value = AetherVK.MOD_ID, dist = Dist.CLIENT)
public final class AetherVK {
    public static final String MOD_ID = "aethervk";
    public static final Logger LOGGER = LogUtils.getLogger();

    private static final long MIN_FRAME_NANOS = 16_000_000L;
    private static final boolean CAPTURE_WORLD_PREVIEW =
            Boolean.getBoolean("aethervk.captureMinecraftFrame");
    private static final boolean SHOW_PROCESSED_FRAME =
            Boolean.getBoolean("aethervk.showProcessedMinecraftFrame");
    /**
     * Vulkan runs on Minecraft's render thread, so it is opt-in for installed jars:
     * -Daethervk.enabled=true (the bridge flags also enable it). Dev runs enable it in build.gradle.
     */
    private static final boolean VULKAN_ENABLED = Boolean.getBoolean("aethervk.enabled")
            || CAPTURE_WORLD_PREVIEW || SHOW_PROCESSED_FRAME;

    /** Test only: quit Minecraft cleanly N seconds after the first world frame (0 = never). */
    private static final long TEST_EXIT_AFTER_SECONDS = Long.getLong("aethervk.testExitAfterSeconds", 0L);
    private long firstWorldFrameNanos = 0L;
    private boolean testExitRequested = false;

    private boolean initialized = false;
    private boolean bridgeStageReported = false;
    private long lastDrawNanos = 0L;
    private long lastMinecraftFrameNanos = 0L;

    public AetherVK(IEventBus modEventBus) {
        NeoForge.EVENT_BUS.addListener(this::onClientTick);
        NeoForge.EVENT_BUS.addListener(this::onRenderFrame);
        NeoForge.EVENT_BUS.addListener(this::onRenderLevelStage);
        NeoForge.EVENT_BUS.addListener(this::onShutdown);
        String version = net.neoforged.fml.ModList.get().getModContainerById(MOD_ID)
                .map(container -> container.getModInfo().getVersion().toString())
                .orElse("unknown");
        LOGGER.info("AetherVK {} loaded. Waiting for the Minecraft window.", version);
    }

    private void onClientTick(ClientTickEvent.Post event) {
        if (initialized) {
            return;
        }

        if (Minecraft.getInstance().getWindow().getWindow() == 0L) {
            return;
        }

        initialized = true;
        ShaderPackInspector.inspectIfRequested(LOGGER);
        if (!VULKAN_ENABLED) {
            LOGGER.info("[AetherVK] Vulkan is disabled. Launch with -Daethervk.enabled=true to start it.");
            return;
        }
        if (CAPTURE_WORLD_PREVIEW || SHOW_PROCESSED_FRAME) {
            configureBridgeResolution();
        }
        if (dev.aethervk.vulkan.IOSurfaceInterop.ENABLED) {
            dev.aethervk.vulkan.IOSurfaceInterop.selfTestGl(LOGGER);
        }
        VulkanBootstrap.initialize(LOGGER);
    }

    /**
     * Bridge processing size: -Daethervk.bridgeResolution=WIDTHxHEIGHT, or by default Minecraft's
     * framebuffer size at startup (full resolution). Any later window size is scaled by the blit.
     */
    private static void configureBridgeResolution() {
        var target = Minecraft.getInstance().getMainRenderTarget();
        int width = target.width;
        int height = target.height;
        String requested = System.getProperty("aethervk.bridgeResolution", "").trim();
        if (!requested.isEmpty()) {
            String[] parts = requested.toLowerCase(java.util.Locale.ROOT).split("x");
            try {
                if (parts.length != 2) {
                    throw new NumberFormatException(requested);
                }
                width = Integer.parseInt(parts[0].trim());
                height = Integer.parseInt(parts[1].trim());
            } catch (NumberFormatException invalid) {
                LOGGER.warn("[AetherVK] Ignoring invalid aethervk.bridgeResolution '{}'; expected e.g. 1280x720.", requested);
                width = target.width;
                height = target.height;
            }
        }
        // Keep it sane: Vulkan image limits and the 640x360 fallback if Minecraft reports nothing yet.
        if (width < 64 || height < 64) {
            width = 640;
            height = 360;
        }
        width = Math.min(width, 4096);
        height = Math.min(height, 4096);
        MinecraftFrameCapture.configureSize(width, height);
        LOGGER.info("[AetherVK] Bridge resolution: {}x{} (Minecraft framebuffer {}x{}).",
                width, height, target.width, target.height);
    }

    private void onShutdown(GameShuttingDownEvent event) {
        LOGGER.info("[AetherVK] GameShuttingDownEvent received; closing render resources.");
        try {
            dev.aethervk.vulkan.GpuInteropBridge.closeGl();
            MinecraftFrameCapture.close(LOGGER);
        } catch (RuntimeException cleanupError) {
            LOGGER.error("[AetherVK] Could not close Minecraft OpenGL capture resources cleanly.", cleanupError);
        } finally {
            VulkanBootstrap.shutdown(LOGGER);
        }
    }

    private void onRenderLevelStage(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_LEVEL) {
            return;
        }

        var target = Minecraft.getInstance().getMainRenderTarget();
        if (target.viewWidth <= 0 || target.viewHeight <= 0) {
            return;
        }

        if (!bridgeStageReported) {
            bridgeStageReported = true;
            LOGGER.info("[AetherVK] Minecraft render bridge checkpoint reached at AFTER_LEVEL (framebuffer={}x{}).",
                    target.viewWidth, target.viewHeight);
        }
        if (firstWorldFrameNanos == 0L) {
            firstWorldFrameNanos = System.nanoTime();
        }
        VulkanBootstrap.tickWindowTest(LOGGER);
        if (TEST_EXIT_AFTER_SECONDS > 0 && !testExitRequested
                && System.nanoTime() - firstWorldFrameNanos > TEST_EXIT_AFTER_SECONDS * 1_000_000_000L) {
            testExitRequested = true;
            LOGGER.info("[AetherVK] Test exit: stopping Minecraft after {} s in the world.", TEST_EXIT_AFTER_SECONDS);
            Minecraft.getInstance().stop();
        }
        if (initialized && SHOW_PROCESSED_FRAME && VulkanBootstrap.isGpuInteropActive()) {
            // Opt-in GPU interop: capture, Vulkan processing and composition in this same frame.
            dev.aethervk.vulkan.GpuInteropBridge.process(target, LOGGER);
        } else if (initialized && VulkanBootstrap.isMinecraftBridgeEnabled()) {
            if (CAPTURE_WORLD_PREVIEW || SHOW_PROCESSED_FRAME) {
                MinecraftFrameCapture.capture(target, LOGGER);
            }
            if (SHOW_PROCESSED_FRAME && VulkanBootstrap.isProcessedOutputAvailable()) {
                MinecraftFrameCapture.presentProcessed(target, VulkanBootstrap.processedWidth(),
                        VulkanBootstrap.processedHeight(), LOGGER);
            }
        }
    }

    private void onRenderFrame(RenderFrameEvent.Post event) {
        if (!initialized) {
            return;
        }

        long now = System.nanoTime();
        // Report visible hitches in the world (100 ms or more between Minecraft frames).
        if (firstWorldFrameNanos != 0L && lastMinecraftFrameNanos != 0L
                && now - lastMinecraftFrameNanos >= 100_000_000L) {
            LOGGER.info("[AetherVK] Minecraft frame stall: {} ms.", (now - lastMinecraftFrameNanos) / 1_000_000L);
        }
        lastMinecraftFrameNanos = now;
        // With processed output, Vulkan must keep pace with Minecraft (FIFO present still caps it at vsync).
        if (!SHOW_PROCESSED_FRAME && now - lastDrawNanos < MIN_FRAME_NANOS) {
            return;
        }
        lastDrawNanos = now;
        VulkanBootstrap.drawFrame(LOGGER);
    }
}
