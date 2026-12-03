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
        VulkanBootstrap.initialize(LOGGER);
    }

    private void onShutdown(GameShuttingDownEvent event) {
        LOGGER.info("[AetherVK] GameShuttingDownEvent received; closing render resources.");
        try {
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
        if (initialized && VulkanBootstrap.isMinecraftBridgeEnabled()) {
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
        // With processed output, Vulkan must keep pace with Minecraft (FIFO present still caps it at vsync).
        if (!SHOW_PROCESSED_FRAME && now - lastDrawNanos < MIN_FRAME_NANOS) {
            return;
        }
        lastDrawNanos = now;
        VulkanBootstrap.drawFrame(LOGGER);
    }
}
