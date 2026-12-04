# AetherVK 0.1.0 — macOS Apple Silicon bootstrap

Experimental client-side Vulkan backend prototype for **Minecraft 1.21.1 + NeoForge**.

> **Experimental.** Minecraft still renders the world with OpenGL. AetherVK's optional bridge takes each finished OpenGL frame, processes it with a Vulkan fragment shader, and composites the result back over Minecraft's OpenGL image. It is **not** a full Vulkan backend: Vulkan does not draw terrain, entities or anything else of the game, it only post-processes the finished picture. AetherVK does not load Iris/OptiFine shader packs and does not run Bliss, BSL or Complementary. If anything in the bridge is unavailable, Minecraft's normal OpenGL image stays on screen.

## Current milestone

Vulkan post-processing bridge for Minecraft, plus a separate Vulkan test window:

- NeoForge client-only mod entry point. Vulkan is opt-in for installed jars (`-Daethervk.enabled=true`; the bridge flags also enable it). `gradle runClient` enables it.
- LWJGL Vulkan binding aligned to Minecraft 1.21.1's LWJGL 3.3.3 line, bundled in `build/libs/aethervk-0.1.0-all.jar` (classes only; the Vulkan loader comes from `VULKAN_SDK` or the system).
- Vulkan instance, portability enumeration, device selection (discrete > integrated GPU), logical device, a separate GLFW test window with swapchain, render pass, depth buffer and per-frame synchronization; swapchain recreation on resize; cleanup on shutdown.
- **Processed-frame bridge** (`-Daethervk.showProcessedMinecraftFrame=true`), described below: every Minecraft frame is processed by a Vulkan fragment shader and composited back, at Minecraft's full framebuffer resolution by default.
- **GPU interop on macOS** (default when supported): the frame travels between OpenGL and Vulkan through shared IOSurfaces, with no CPU copies and no added frame of delay. Otherwise a CPU path (PBO readback, upload, readback) is used automatically.
- Optional user SPIR-V fragment shader for the processing step, and a read-only shader-pack inspector.
- Graceful failure logging and cleanup.

Not done: rendering Minecraft's world through Vulkan, replacing Minecraft's renderer, or Iris shader-pack compatibility. Known limitation: on macOS the separate test window can freeze while you drag its edge to resize it, then redraws when you let go.

## Tested on

- MacBook Air M4 (Apple Silicon), macOS 26.6.2
- Vulkan SDK 1.4.363.1 with the KosmicKrisp driver (26.2.99)
- Zulu OpenJDK 21.0.11, LWJGL 3.3.3, Gradle 9.9.1
- Minecraft 1.21.1, NeoForge 21.1.172

Drivers tested: KosmicKrisp (Vulkan SDK 1.4.363), MoltenVK 1.4.2 (Vulkan SDK) and MoltenVK 1.2.6 (LWJGL's bundled loader, used when `VULKAN_SDK` is not set).

Measurements on 2026-12-03 (MacBook Air M4, processed-frame bridge, world loaded; FPS varies roughly ±10% between runs with chunk loading, weather and temperature):

| Path | Resolution | Minecraft FPS | Delay of the processed image |
|---|---|---|---|
| GPU interop (MoltenVK 1.2.6) | 1708x960 | ~92–104 | same frame (bridge work ~4–5 ms per frame) |
| CPU bridge (MoltenVK 1.2.6) | 1708x960 | ~101 | ~21 ms |
| CPU bridge (KosmicKrisp) | 1708x960 | ~82 | ~25 ms |
| CPU bridge (KosmicKrisp) | 1280x720 | ~106 | ~19 ms |

The bridge ran with Khronos synchronization validation on KosmicKrisp (CPU path) and SDK MoltenVK 1.4.2 (GPU interop) with no validation errors or synchronization hazards; the validation layer cannot be loaded with LWJGL's MoltenVK 1.2.6. Colors and orientation were checked visually by the author on both paths.

Other setups have not been tested.

## Requirements

- macOS on Apple Silicon for the first target.
- JDK 21.
- Gradle (developed with 9.9.1).
- Minecraft 1.21.1 and NeoForge 21.1.172 for testing.
- Current macOS Vulkan SDK recommended. On Apple Silicon, the current Khronos documentation recommends the KosmicKrisp Vulkan-on-Metal driver through the SDK. Driver availability and feature coverage depend on the installed SDK and macOS version.

The project does **not** bundle a GPU driver. Install the Vulkan SDK from the official LunarG site and follow its macOS setup guide. If `VULKAN_SDK` points to the SDK root, AetherVK attempts to use `$VULKAN_SDK/lib/libvulkan.1.dylib`. Otherwise LWJGL uses its default macOS Vulkan native provider.

## Build

From this directory:

```bash
gradle --version
gradle build
```

The resulting mod JAR will be in `build/libs/`.

If you use IntelliJ IDEA, open this directory as a Gradle project and let it import the Gradle model. A Gradle wrapper is not included in this repository yet, so use a locally installed Gradle.

## Run the development client

```bash
gradle runClient
```

Use a clean NeoForge 1.21.1 profile for initial testing. Read `latest.log` and search for `[AetherVK]`. A separate window titled "AetherVK Vulkan Test" should appear next to Minecraft. It shows a rotating textured cube, or the processed image with `-Daethervk.captureMinecraftFrame=true`. With `-Daethervk.showProcessedMinecraftFrame=true` the window stays hidden and the processed image appears in Minecraft itself.

## Source layout

- `src/main/java`: the NeoForge mod (entry point, Minecraft bridge, its `VulkanBootstrap`).
- `common/src/main/java`: Vulkan classes shared by the mod and the standalone test (`TrianglePipeline`, `TextureImage`, `DepthBuffer`, `MemoryTypeSelector`, `FragmentShaders`). Both builds compile this folder.
- `standalone/`: the same textured cube as a plain GLFW app outside Minecraft, with its own `VulkanBootstrap`.

## Shaders

The triangle shaders live in `src/main/resources/assets/aethervk/shaders/`. The compiled `.spv` files are committed. To rebuild them after editing the GLSL, install the Vulkan SDK and run `glslc triangle.vert -o triangle.vert.spv` (and the same for `triangle.frag`).

### Custom Vulkan fragment shader preview

AetherVK can load a user-supplied SPIR-V fragment shader for its Vulkan image-processing path. The shader processes a captured copy of the Minecraft image; it does not replace Minecraft's renderer. It also does not load OptiFine/Iris shader-pack ZIPs.

1. Write a GLSL fragment shader compatible with the interface in `src/main/resources/assets/aethervk/shaders/triangle.frag` (set 0, binding 1 is the cube texture; locations 0 and 1 are vertex color and UV).
2. To keep the captured image's colors, compile `examples/shaders/passthrough.frag` with the Vulkan SDK: `glslc examples/shaders/passthrough.frag -o triangle.frag.spv`. `examples/shaders/channel-swap.frag` intentionally swaps red and blue. The grayscale effect has source and precompiled files at `examples/shaders/grayscale.frag` and `examples/shaders/grayscale.frag.spv`.
3. Copy the shader you want as `triangle.frag.spv` to `<Minecraft game directory>/config/aethervk/shaders/triangle.frag.spv`. For grayscale, copy `examples/shaders/grayscale.frag.spv` directly; no compile step is needed.
4. Start the client with `-Daethervk.captureMinecraftFrame=true` to feed the sampled texture from the Minecraft world. AetherVK validates the SPIR-V header and size, logs the selected path, and falls back to its bundled shader if the file is invalid or Vulkan rejects its module or pipeline.

The custom-shader implementation is intentionally limited to a fragment shader for the preview pipeline. Full shader-pack parsing, world rendering, and Iris compatibility remain future work.

### Optional shader-pack inspection

The first read-only pack-inspection step can scan a folder or ZIP under `<Minecraft game directory>/shaderpacks/`:

```bash
gradle -Daethervk.inspectShaderPack='ExamplePack.zip' runClient
```

It looks for a `shaders/` folder, lists shader source files, and reads a bounded `shaders.properties` file. It does not extract pack files, compile them, or connect them to rendering. Folder and ZIP scanning are limited to 20,000 entries; properties files are limited to 256 KiB. This is a diagnostic foundation, not Iris compatibility.

### Processed-frame bridge (Vulkan post-processing of Minecraft's frame)

```bash
gradle -Daethervk.showProcessedMinecraftFrame=true runClient
```

What happens each frame, at NeoForge's `RenderLevelStageEvent.AFTER_LEVEL` (after Minecraft has drawn the world with OpenGL, before the HUD):

1. Minecraft's OpenGL color target is copied (scaled) to the bridge size.
2. Vulkan samples that image in a full-screen pass with the fragment shader (the bundled one, or your own SPIR-V; see above) into an offscreen image. Nothing is presented to the test window, so Vulkan does not limit Minecraft's frame rate; the test window stays hidden.
3. The result is copied back and blitted over Minecraft's OpenGL target (flipping Y). Minecraft then draws its HUD on top and presents as usual.

Two transports, chosen automatically:

- **GPU interop (macOS, default when supported).** Two BGRA8 IOSurfaces are shared: OpenGL sees them as `GL_TEXTURE_RECTANGLE` textures (`CGLTexImageIOSurface2D`), Vulkan imports them as images through `VK_EXT_metal_objects`. OpenGL and Vulkan are synchronized on the CPU with `glFenceSync`/`glClientWaitSync` and a Vulkan fence, so the processed image is composited in the same frame it was captured. Requires a driver with `VK_EXT_metal_objects` (MoltenVK, including LWJGL's MoltenVK 1.2.6). KosmicKrisp does not expose it and uses the CPU path. A short self-test runs at startup; if it fails, the CPU path is used. Force the CPU path with `-Daethervk.gpuInterop=false`.
- **CPU path.** OpenGL reads the frame into a ring of three pixel-buffer objects, Vulkan uploads it to a texture, processes it, and copies the result to host memory; OpenGL uploads and blits it. The processed image arrives about one to two frames late (~20 ms measured).

Resolution: by default the bridge uses Minecraft's framebuffer size at startup (full resolution). Choose another size with `-Daethervk.bridgeResolution=1280x720` (faster, slightly softer). If the Minecraft window is later resized, the processed image is scaled to it; an aspect-ratio change stretches it until the next start.

Logs: search `latest.log` for `[AetherVK]`. Once per second the bridge logs `Bridge stats` (CPU path: FPS, new Vulkan images per second, capture-to-screen latency) or `Interop stats` (GPU path: FPS, images per second, bridge time per frame).

Safety: the texture upload fence wait of the CPU path is limited to 250 ms (`-Daethervk.textureUploadFenceTimeoutNanos=<ns>`); on timeout only the bridge is disabled. Readback forces alpha to opaque. If the Vulkan output format is not BGRA8 sRGB, the bridge disables itself and Minecraft's image is left untouched.

This proves that a Vulkan shader can process Minecraft's picture every frame with low overhead. It is still not a Vulkan renderer for Minecraft, and custom fragment shaders must use AetherVK's interface; Iris/OptiFine packs are not supported.

### Preview-only capture

```bash
gradle -Daethervk.captureMinecraftFrame=true runClient
```

Captures Minecraft's frame up to five times per second and shows the Vulkan-processed result in the separate test window only; Minecraft's screen is not modified. Without either capture option, the test window shows a rotating textured cube.

## macOS SDK configuration

If the Vulkan SDK installer does not configure `VULKAN_SDK` in the shell that launches your IDE, set it in that environment. You can also explicitly select the loader:

```text
-Daethervk.vulkanLibrary=/absolute/path/to/libvulkan.1.dylib
```

Do not copy random Vulkan `.dylib` files into the Minecraft installation. Use the SDK's documented loader/driver setup.

## Roadmap

1. **0.1 — Vulkan bootstrap:** instance + physical/logical device. Done.
2. **0.2 to 0.9 — Standalone presentation test:** surface, swapchain, image views, command buffers, synchronization, render pass, framebuffers, a clear-and-present test, a first triangle (vertex buffer, graphics pipeline, GLSL shaders), rotation through a push constant, swapchain recreation on resize and a clean shutdown, all in a separate window. Done.
3. **Processed-frame bridge:** Vulkan fragment-shader post-processing of every Minecraft frame, composited back over Minecraft's OpenGL image at full resolution; offscreen Vulkan rendering (no vsync limit); GPU interop through IOSurfaces on macOS with automatic CPU fallback. Done and visually verified on the tested Mac. Minecraft's world renderer remains OpenGL.
4. **Initial shader-pack inspector:** safely find `shaders/` in folders and ZIPs, list shader source files, and read a bounded `shaders.properties` file. Inspection is complete; preprocessing, program parsing, GLSL compilation, and use in rendering remain future work.
5. **Iris compatibility layer:** implement program/pass scheduling, uniforms, samplers, image formats, shadow passes and G-buffer semantics.
6. **Shader coverage:** test simple packs first, then progressively test BSL, Complementary and Bliss. Compatibility will be feature-by-feature, not guaranteed for every pack.
7. **Later — Windows/Linux:** platform-specific native selection, surface extensions and driver testing.

## Important architecture note

A Vulkan instance/device alone cannot render Minecraft. The difficult part is the renderer bridge: Minecraft 1.21.1 is built around its existing OpenGL renderer and window/context lifecycle. AetherVK must eventually own a compatible presentation path and recreate Minecraft's required world-rendering behavior (terrain, entities, particles, transparency, depth, shadows, post-processing, resource reloads, etc.). Iris shader packs are a substantial runtime contract, not just GLSL files. This project deliberately validates Vulkan first before attempting that larger rewrite.

## License

The starter source is MIT licensed. Third-party shader packs retain their own licenses; AetherVK will load user-provided packs and will not redistribute them.
