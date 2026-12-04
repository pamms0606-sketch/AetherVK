package dev.aethervk.vulkan;

import net.minecraft.client.Minecraft;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Mod fragment-shader source: an optional user shader in Minecraft's config folder, else the bundled one. */
final class ShaderBinaryLoader {
    private static final int MAX_SHADER_BYTES = FragmentShaders.MAX_SHADER_BYTES;

    private ShaderBinaryLoader() {}

    static FragmentShaders.Loaded loadFragment(Logger logger) {
        Path gameDirectory = Minecraft.getInstance().gameDirectory.toPath().toAbsolutePath().normalize();
        Path customShader = gameDirectory.resolve("config/aethervk/shaders/triangle.frag.spv").normalize();
        if (!customShader.startsWith(gameDirectory)) {
            logger.warn("[AetherVK] Custom shader path escaped the game directory; using bundled shader.");
            return new FragmentShaders.Loaded(FragmentShaders.bundled(logger), false);
        }

        if (Files.isRegularFile(customShader)) {
            try {
                long size = Files.size(customShader);
                if (size > MAX_SHADER_BYTES) {
                    throw new IllegalArgumentException("SPIR-V file exceeds 4 MiB.");
                }
                byte[] bytes = Files.readAllBytes(customShader);
                FragmentShaders.validate(bytes);
                logger.info("[AetherVK] Loaded custom Vulkan fragment shader: {}", customShader);
                return new FragmentShaders.Loaded(bytes, true);
            } catch (IOException | IllegalArgumentException error) {
                logger.error("[AetherVK] Could not load custom fragment shader at {}. Using bundled shader: {}",
                        customShader, error.getMessage());
            }
        } else {
            logger.info("[AetherVK] No custom fragment shader found. Using bundled shader. To override, place a SPIR-V file at {}.", customShader);
        }
        return new FragmentShaders.Loaded(FragmentShaders.bundled(logger), false);
    }

}
