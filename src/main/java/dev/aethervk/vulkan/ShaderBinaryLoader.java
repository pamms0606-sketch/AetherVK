package dev.aethervk.vulkan;

import net.minecraft.client.Minecraft;
import org.slf4j.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;

/** Loads an optional user fragment shader, falling back to the bundled preview shader. */
final class ShaderBinaryLoader {
    private static final String FRAGMENT_RESOURCE = "/assets/aethervk/shaders/triangle.frag.spv";
    private static final int SPIRV_MAGIC = 0x07230203;
    private static final int MAX_SHADER_BYTES = 4 * 1024 * 1024;

    private ShaderBinaryLoader() {}

    record LoadedFragment(byte[] code, boolean custom) {}

    static LoadedFragment loadFragment(Logger logger) {
        Path gameDirectory = Minecraft.getInstance().gameDirectory.toPath().toAbsolutePath().normalize();
        Path customShader = gameDirectory.resolve("config/aethervk/shaders/triangle.frag.spv").normalize();
        if (!customShader.startsWith(gameDirectory)) {
            logger.warn("[AetherVK] Custom shader path escaped the game directory; using bundled shader.");
            return new LoadedFragment(bundledFragment(logger), false);
        }

        if (Files.isRegularFile(customShader)) {
            try {
                long size = Files.size(customShader);
                if (size > MAX_SHADER_BYTES) {
                    throw new IllegalArgumentException("SPIR-V file exceeds 4 MiB.");
                }
                byte[] bytes = Files.readAllBytes(customShader);
                validate(bytes);
                logger.info("[AetherVK] Loaded custom Vulkan fragment shader: {}", customShader);
                return new LoadedFragment(bytes, true);
            } catch (IOException | IllegalArgumentException error) {
                logger.error("[AetherVK] Could not load custom fragment shader at {}. Using bundled shader: {}",
                        customShader, error.getMessage());
            }
        } else {
            logger.info("[AetherVK] No custom fragment shader found. Using bundled shader. To override, place a SPIR-V file at {}.", customShader);
        }
        return new LoadedFragment(bundledFragment(logger), false);
    }

    static byte[] bundledFragment(Logger logger) {
        try (InputStream stream = ShaderBinaryLoader.class.getResourceAsStream(FRAGMENT_RESOURCE)) {
            if (stream == null) {
                throw new IOException("Bundled fragment shader is missing: " + FRAGMENT_RESOURCE);
            }
            byte[] bytes = stream.readAllBytes();
            validate(bytes);
            return bytes;
        } catch (IOException | IllegalArgumentException error) {
            logger.error("[AetherVK] Bundled Vulkan fragment shader is invalid.", error);
            throw new IllegalStateException("AetherVK cannot create a Vulkan pipeline without a valid fragment shader.", error);
        }
    }

    private static void validate(byte[] bytes) {
        if (bytes.length < 20 || bytes.length > MAX_SHADER_BYTES || (bytes.length & 3) != 0) {
            throw new IllegalArgumentException("SPIR-V size must be 20 bytes to 4 MiB and divisible by 4.");
        }
        int magic = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getInt();
        if (magic != SPIRV_MAGIC) {
            throw new IllegalArgumentException("File does not have the SPIR-V magic number.");
        }
    }
}
