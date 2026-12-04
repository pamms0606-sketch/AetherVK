package dev.aethervk.vulkan;

import org.slf4j.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.function.Function;

/**
 * Where TrianglePipeline gets its fragment shader. Shared by the mod and the standalone test:
 * by default only the bundled shader is used; the mod installs a source that can also load a user
 * shader from Minecraft's config folder.
 */
final class FragmentShaders {
    static final String BUNDLED_RESOURCE = "/assets/aethervk/shaders/triangle.frag.spv";
    static final int SPIRV_MAGIC = 0x07230203;
    static final int MAX_SHADER_BYTES = 4 * 1024 * 1024;

    /** SPIR-V bytes and whether they came from a user file (so a failure can fall back to the bundled one). */
    record Loaded(byte[] code, boolean custom) {}

    private static Function<Logger, Loaded> source = logger -> new Loaded(bundled(logger), false);

    private FragmentShaders() {}

    static void setSource(Function<Logger, Loaded> newSource) {
        source = newSource;
    }

    static Loaded load(Logger logger) {
        return source.apply(logger);
    }

    static byte[] bundled(Logger logger) {
        try (InputStream stream = FragmentShaders.class.getResourceAsStream(BUNDLED_RESOURCE)) {
            if (stream == null) {
                throw new IOException("Bundled fragment shader is missing: " + BUNDLED_RESOURCE);
            }
            byte[] bytes = stream.readAllBytes();
            validate(bytes);
            return bytes;
        } catch (IOException | IllegalArgumentException error) {
            logger.error("[AetherVK] Bundled Vulkan fragment shader is invalid.", error);
            throw new IllegalStateException("AetherVK cannot create a Vulkan pipeline without a valid fragment shader.", error);
        }
    }

    static void validate(byte[] bytes) {
        if (bytes.length < 20 || bytes.length > MAX_SHADER_BYTES || (bytes.length & 3) != 0) {
            throw new IllegalArgumentException("SPIR-V size must be 20 bytes to 4 MiB and divisible by 4.");
        }
        int magic = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getInt();
        if (magic != SPIRV_MAGIC) {
            throw new IllegalArgumentException("File does not have the SPIR-V magic number.");
        }
    }
}
