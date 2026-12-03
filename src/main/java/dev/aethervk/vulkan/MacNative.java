package dev.aethervk.vulkan;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.system.libffi.FFICIF;
import org.lwjgl.system.libffi.FFIType;
import org.lwjgl.system.macosx.DynamicLinkLoader;

import java.nio.ByteBuffer;

import static org.lwjgl.system.libffi.LibFFI.*;

/**
 * Minimal calls into macOS C APIs (IOSurface, CoreFoundation, CGL) that LWJGL 3.3.3 has no bindings for.
 * Uses LWJGL's bundled libffi so any C signature can be called. Only for the opt-in GPU interop path.
 */
final class MacNative {
    static final int RTLD_LAZY = 0x1;
    static final int RTLD_GLOBAL = 0x8;

    private MacNative() {}

    /** Opens a system framework binary, e.g. "IOSurface" -> /System/Library/Frameworks/IOSurface.framework/IOSurface. */
    static long openFramework(String name) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            String path = "/System/Library/Frameworks/" + name + ".framework/" + name;
            long handle = DynamicLinkLoader.dlopen(stack.UTF8(path), RTLD_LAZY | RTLD_GLOBAL);
            if (handle == 0L) {
                throw new IllegalStateException("dlopen failed for " + path);
            }
            return handle;
        }
    }

    /** Address of a function or global variable. */
    static long symbol(long library, String name) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            long address = DynamicLinkLoader.dlsym(library, stack.ASCII(name));
            if (address == 0L) {
                throw new IllegalStateException("dlsym failed for " + name);
            }
            return address;
        }
    }

    /** Value of a global pointer variable, e.g. a CFStringRef constant like kIOSurfaceWidth. */
    static long pointerVariable(long library, String name) {
        return MemoryUtil.memGetAddress(symbol(library, name));
    }

    /**
     * Calls a C function. Each argument is either an Integer (C int / uint32) or a Long (pointer or
     * 64-bit integer such as CFIndex). Returns the raw 64-bit result (pointer, or int sign-extended).
     */
    static long call(long function, FFIType returnType, Object... args) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            PointerBuffer argTypes = stack.mallocPointer(Math.max(1, args.length));
            PointerBuffer argValues = stack.mallocPointer(Math.max(1, args.length));
            for (int i = 0; i < args.length; i++) {
                Object arg = args[i];
                if (arg instanceof Integer value) {
                    ByteBuffer slot = stack.malloc(8, 8);
                    slot.putInt(0, value);
                    argTypes.put(i, ffi_type_sint32);
                    argValues.put(i, MemoryUtil.memAddress(slot));
                } else if (arg instanceof Long value) {
                    ByteBuffer slot = stack.malloc(8, 8);
                    slot.putLong(0, value);
                    argTypes.put(i, ffi_type_pointer);
                    argValues.put(i, MemoryUtil.memAddress(slot));
                } else {
                    throw new IllegalArgumentException("Unsupported native argument type: " + arg);
                }
            }
            argTypes.limit(args.length);
            argValues.limit(args.length);
            FFICIF cif = FFICIF.calloc(stack);
            int status = ffi_prep_cif(cif, FFI_DEFAULT_ABI, returnType, args.length == 0 ? null : argTypes);
            if (status != FFI_OK) {
                throw new IllegalStateException("ffi_prep_cif failed: " + status);
            }
            ByteBuffer result = stack.calloc(8, 16);
            ffi_call(cif, function, result, args.length == 0 ? null : argValues);
            if (returnType == ffi_type_sint32 || returnType == ffi_type_uint32) {
                return result.getInt(0);
            }
            return result.getLong(0);
        }
    }
}
