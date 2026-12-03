package dev.aethervk.vulkan;

import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL32;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;

import static org.lwjgl.system.libffi.LibFFI.*;

/**
 * Opt-in (-Daethervk.gpuInterop=true) GPU sharing between Minecraft's OpenGL and Vulkan through an
 * IOSurface, so the bridge does not copy pixels through the CPU.
 *
 * <p>OpenGL side: CGLTexImageIOSurface2D, which on macOS requires GL_TEXTURE_RECTANGLE.
 * Synchronization uses glFenceSync + glClientWaitSync (never glFinish).
 */
public final class IOSurfaceInterop {
    public static final boolean ENABLED = Boolean.getBoolean("aethervk.gpuInterop");

    static final int GL_TEXTURE_RECTANGLE = 0x84F5;
    static final int GL_TEXTURE_BINDING_RECTANGLE = 0x84F6;
    private static final int GL_BGRA = 0x80E1;
    private static final int GL_UNSIGNED_INT_8_8_8_8_REV = 0x8367;
    private static final int BGRA_FOURCC = 0x42475241; // 'BGRA'
    private static final int K_CF_NUMBER_SINT32 = 3;
    private static final int K_IOSURFACE_LOCK_READ_ONLY = 1;

    private static boolean loaded;
    private static long ioSurfaceCreate, ioSurfaceLock, ioSurfaceUnlock, ioSurfaceGetBaseAddress,
            ioSurfaceGetBytesPerRow;
    private static long keyWidth, keyHeight, keyBytesPerElement, keyPixelFormat;
    private static long cfDictionaryCreateMutable, cfDictionarySetValue, cfNumberCreate, cfRelease;
    private static long cfKeyCallbacks, cfValueCallbacks;
    private static long cglGetCurrentContext, cglTexImageIOSurface2D;

    private IOSurfaceInterop() {}

    private static synchronized void ensureLoaded() {
        if (loaded) {
            return;
        }
        long ioSurface = MacNative.openFramework("IOSurface");
        long coreFoundation = MacNative.openFramework("CoreFoundation");
        long openGl = MacNative.openFramework("OpenGL");
        ioSurfaceCreate = MacNative.symbol(ioSurface, "IOSurfaceCreate");
        ioSurfaceLock = MacNative.symbol(ioSurface, "IOSurfaceLock");
        ioSurfaceUnlock = MacNative.symbol(ioSurface, "IOSurfaceUnlock");
        ioSurfaceGetBaseAddress = MacNative.symbol(ioSurface, "IOSurfaceGetBaseAddress");
        ioSurfaceGetBytesPerRow = MacNative.symbol(ioSurface, "IOSurfaceGetBytesPerRow");
        keyWidth = MacNative.pointerVariable(ioSurface, "kIOSurfaceWidth");
        keyHeight = MacNative.pointerVariable(ioSurface, "kIOSurfaceHeight");
        keyBytesPerElement = MacNative.pointerVariable(ioSurface, "kIOSurfaceBytesPerElement");
        keyPixelFormat = MacNative.pointerVariable(ioSurface, "kIOSurfacePixelFormat");
        cfDictionaryCreateMutable = MacNative.symbol(coreFoundation, "CFDictionaryCreateMutable");
        cfDictionarySetValue = MacNative.symbol(coreFoundation, "CFDictionarySetValue");
        cfNumberCreate = MacNative.symbol(coreFoundation, "CFNumberCreate");
        cfRelease = MacNative.symbol(coreFoundation, "CFRelease");
        cfKeyCallbacks = MacNative.symbol(coreFoundation, "kCFTypeDictionaryKeyCallBacks");
        cfValueCallbacks = MacNative.symbol(coreFoundation, "kCFTypeDictionaryValueCallBacks");
        cglGetCurrentContext = MacNative.symbol(openGl, "CGLGetCurrentContext");
        cglTexImageIOSurface2D = MacNative.symbol(openGl, "CGLTexImageIOSurface2D");
        loaded = true;
    }

    /** Creates a BGRA8 IOSurface. Release with {@link #release(long)}. */
    static long createSurface(int width, int height) {
        ensureLoaded();
        long dict = MacNative.call(cfDictionaryCreateMutable, ffi_type_pointer, 0L, 0L, cfKeyCallbacks, cfValueCallbacks);
        if (dict == 0L) {
            throw new IllegalStateException("CFDictionaryCreateMutable failed.");
        }
        try {
            putInt(dict, keyWidth, width);
            putInt(dict, keyHeight, height);
            putInt(dict, keyBytesPerElement, 4);
            putInt(dict, keyPixelFormat, BGRA_FOURCC);
            long surface = MacNative.call(ioSurfaceCreate, ffi_type_pointer, dict);
            if (surface == 0L) {
                throw new IllegalStateException("IOSurfaceCreate failed for " + width + "x" + height + ".");
            }
            return surface;
        } finally {
            MacNative.call(cfRelease, ffi_type_void, dict);
        }
    }

    private static void putInt(long dict, long key, int value) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            long number = MacNative.call(cfNumberCreate, ffi_type_pointer, 0L, (long) K_CF_NUMBER_SINT32,
                    MemoryUtil.memAddress(stack.ints(value)));
            if (number == 0L) {
                throw new IllegalStateException("CFNumberCreate failed.");
            }
            MacNative.call(cfDictionarySetValue, ffi_type_void, dict, key, number);
            MacNative.call(cfRelease, ffi_type_void, number);
        }
    }

    static void release(long surface) {
        if (surface != 0L) {
            MacNative.call(cfRelease, ffi_type_void, surface);
        }
    }

    /**
     * Creates a GL_TEXTURE_RECTANGLE backed by the IOSurface (current GL context). Restores the previous
     * rectangle texture binding. Returns the GL texture name.
     */
    static int createRectangleTexture(long surface, int width, int height) {
        ensureLoaded();
        long context = MacNative.call(cglGetCurrentContext, ffi_type_pointer);
        if (context == 0L) {
            throw new IllegalStateException("No current CGL context.");
        }
        int previous = GL11.glGetInteger(GL_TEXTURE_BINDING_RECTANGLE);
        int texture = GL11.glGenTextures();
        try {
            GL11.glBindTexture(GL_TEXTURE_RECTANGLE, texture);
            int error = (int) MacNative.call(cglTexImageIOSurface2D, ffi_type_sint32, context, GL_TEXTURE_RECTANGLE,
                    GL11.GL_RGBA, width, height, GL_BGRA, GL_UNSIGNED_INT_8_8_8_8_REV, surface, 0);
            if (error != 0) {
                throw new IllegalStateException("CGLTexImageIOSurface2D failed: CGLError " + error);
            }
            GL11.glTexParameteri(GL_TEXTURE_RECTANGLE, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL_TEXTURE_RECTANGLE, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
            return texture;
        } catch (RuntimeException error) {
            GL11.glDeleteTextures(texture);
            throw error;
        } finally {
            GL11.glBindTexture(GL_TEXTURE_RECTANGLE, previous);
        }
    }

    /** Waits until all GL commands issued so far have completed on the GPU (no glFinish). */
    static void waitForGl(long timeoutNanos) {
        long sync = GL32.glFenceSync(GL32.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        if (sync == 0L) {
            throw new IllegalStateException("glFenceSync failed.");
        }
        try {
            int status = GL32.glClientWaitSync(sync, GL32.GL_SYNC_FLUSH_COMMANDS_BIT, timeoutNanos);
            if (status != GL32.GL_ALREADY_SIGNALED && status != GL32.GL_CONDITION_SATISFIED) {
                throw new IllegalStateException("glClientWaitSync did not complete: 0x" + Integer.toHexString(status));
            }
        } finally {
            GL32.glDeleteSync(sync);
        }
    }

    /** CPU read of one BGRA pixel as a little-endian int (0xAARRGGBB). Test/diagnostics only. */
    static int readPixel(long surface, int x, int y) {
        ensureLoaded();
        int lock = (int) MacNative.call(ioSurfaceLock, ffi_type_sint32, surface, K_IOSURFACE_LOCK_READ_ONLY, 0L);
        if (lock != 0) {
            throw new IllegalStateException("IOSurfaceLock failed: " + lock);
        }
        try {
            long base = MacNative.call(ioSurfaceGetBaseAddress, ffi_type_pointer, surface);
            long bytesPerRow = MacNative.call(ioSurfaceGetBytesPerRow, ffi_type_pointer, surface);
            return MemoryUtil.memGetInt(base + y * bytesPerRow + x * 4L);
        } finally {
            MacNative.call(ioSurfaceUnlock, ffi_type_sint32, surface, K_IOSURFACE_LOCK_READ_ONLY, 0L);
        }
    }

    /**
     * Step 2 self-test: OpenGL clears an IOSurface-backed rectangle texture, then the CPU checks that the
     * colour landed in the IOSurface. Proves GL writes reach shared memory. Restores all touched GL state.
     */
    public static boolean selfTestGl(Logger logger) {
        int width = 64;
        int height = 64;
        long surface = 0L;
        int texture = 0;
        int framebuffer = 0;
        int previousDraw = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        boolean scissor = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            FloatBuffer previousClear = stack.mallocFloat(4);
            GL11.glGetFloatv(GL11.GL_COLOR_CLEAR_VALUE, previousClear);
            ByteBuffer previousMask = stack.malloc(4);
            GL11.glGetBooleanv(GL11.GL_COLOR_WRITEMASK, previousMask);
            try {
                surface = createSurface(width, height);
                texture = createRectangleTexture(surface, width, height);
                framebuffer = GL30.glGenFramebuffers();
                GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, framebuffer);
                GL30.glFramebufferTexture2D(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0,
                        GL_TEXTURE_RECTANGLE, texture, 0);
                int status = GL30.glCheckFramebufferStatus(GL30.GL_DRAW_FRAMEBUFFER);
                if (status != GL30.GL_FRAMEBUFFER_COMPLETE) {
                    throw new IllegalStateException("IOSurface framebuffer incomplete: 0x" + Integer.toHexString(status));
                }
                GL11.glDisable(GL11.GL_SCISSOR_TEST);
                GL11.glColorMask(true, true, true, true);
                GL11.glClearColor(0.2f, 0.4f, 0.8f, 1.0f);
                GL11.glClear(GL11.GL_COLOR_BUFFER_BIT);
                waitForGl(1_000_000_000L);
                int pixel = readPixel(surface, width / 2, height / 2);
                int r = (pixel >> 16) & 0xFF, g = (pixel >> 8) & 0xFF, b = pixel & 0xFF, a = (pixel >>> 24);
                boolean ok = Math.abs(r - 51) <= 2 && Math.abs(g - 102) <= 2 && Math.abs(b - 204) <= 2 && a == 255;
                logger.info("[AetherVK] GPU interop step 2 (GL -> IOSurface): read RGBA {},{},{},{} (expected 51,102,204,255): {}.",
                        r, g, b, a, ok ? "OK" : "MISMATCH");
                return ok;
            } finally {
                GL11.glClearColor(previousClear.get(0), previousClear.get(1), previousClear.get(2), previousClear.get(3));
                GL11.glColorMask(previousMask.get(0) != 0, previousMask.get(1) != 0,
                        previousMask.get(2) != 0, previousMask.get(3) != 0);
                if (scissor) {
                    GL11.glEnable(GL11.GL_SCISSOR_TEST);
                }
                GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, previousDraw);
                if (framebuffer != 0) {
                    GL30.glDeleteFramebuffers(framebuffer);
                }
                if (texture != 0) {
                    GL11.glDeleteTextures(texture);
                }
                release(surface);
            }
        } catch (RuntimeException error) {
            logger.error("[AetherVK] GPU interop step 2 (GL -> IOSurface) failed.", error);
            return false;
        }
    }
}
