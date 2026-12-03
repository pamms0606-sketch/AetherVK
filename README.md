# AetherVK 0.1.0 — macOS Apple Silicon bootstrap

Experimental client-side Vulkan backend prototype for **Minecraft 1.21.1 + NeoForge**.

> This is an experimental development milestone, not a finished shader mod. Minecraft still renders the world with OpenGL. AetherVK can capture that output, process it with a Vulkan fragment shader, and—when `aethervk.showProcessedMinecraftFrame=true` is enabled—copy the result back onto Minecraft's OpenGL target through CPU memory. A separate GLFW Vulkan test window remains available. AetherVK does not parse Iris shader packs or run Bliss/BSL/Complementary. If the Vulkan bridge is unavailable, Minecraft's normal renderer remains active.

## Current milestone

Vulkan image-processing prototype for Minecraft, with a separate test window:

- NeoForge client-only mod entry point.
- LWJGL Vulkan binding aligned to Minecraft 1.21.1's LWJGL 3.3.3 line.
- macOS Apple Silicon native classifier selected automatically when building on an ARM Mac.
- Optional Vulkan SDK loader selection through `VULKAN_SDK` or `-Daethervk.vulkanLibrary=...`.
- Vulkan instance creation, portability-enumeration support, physical-device enumeration, graphics queue-family selection and logical-device creation.
- Vulkan surface for a separate GLFW window (`GLFW_NO_API`) and a swapchain.
- Swapchain image views, render pass, framebuffers, command pool and command buffers, semaphores and a fence.
- A frame loop driven by Minecraft's `RenderFrameEvent.Post` (capped at about 60 frames per second) that presents a rotating, textured cube in preview mode. With processed-screen mode enabled, the separate Vulkan window instead displays the latest processed Minecraft image.
- Optional 640x360 Minecraft framebuffer capture through a three-buffer OpenGL PBO ring, Vulkan texture upload, custom fragment-shader processing, and CPU readback/composite back to Minecraft at up to 60 captures per second.
- Swapchain recreation when the window is resized (the triangle keeps its proportions).
- Vulkan resources are freed when the game shuts down (`GameShuttingDownEvent`).
- Graceful failure logging and cleanup.

Not done yet: direct GPU interop, replacing Minecraft's renderer, or rendering Minecraft's world natively through Vulkan. The optional bridge uses CPU readback/upload and is intentionally experimental. Known limitation: on macOS the separate test window can freeze while you drag its edge to resize it, then redraws when you let go.

## Tested on

- MacBook Air M4 (Apple Silicon), macOS 26.6.2
- Vulkan SDK 1.4.363.1 with the KosmicKrisp driver (26.2.99)
- Zulu OpenJDK 21.0.11, LWJGL 3.3.3, Gradle 9.9.1
- Minecraft 1.21.1, NeoForge 21.1.172

Runtime checks on 2026-11-23: processed-screen mode recorded 850 OpenGL-to-Vulkan captures in about 15 seconds on MoltenVK 1.2.6. The client log contained no capture errors, Vulkan `VUID` messages, or synchronization hazards. This run did not log an explicit validation-layer activation line, so it confirms the absence of reported errors, not that validation was active. Separately, the standalone renderer presented 300 frames and shut down normally on KosmicKrisp 1.4.363, SDK MoltenVK 1.4.2, and LWJGL MoltenVK 1.2.6, with synchronization validation enabled; none of those logs contained hazards or Vulkan validation errors.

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

Use a clean NeoForge 1.21.1 profile for initial testing. Read `latest.log` and search for `[AetherVK]`. A separate window titled "AetherVK Vulkan Test" should appear next to Minecraft. In preview mode it shows a rotating textured cube; processed-screen mode shows the latest captured Minecraft image.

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

### Minecraft render bridge checkpoint

The client listens to NeoForge's `RenderLevelStageEvent.AFTER_LEVEL`. To enable the experimental bridge, start the development client with:

```bash
gradle -Daethervk.captureMinecraftFrame=true runClient
```

When a world is open, AetherVK downsamples the main OpenGL target to 640x360 and transfers it to the Vulkan preview texture. Preview-only capture is capped at five times per second. With processed screen output enabled, it captures up to 60 times per second; the separate Vulkan window displays the latest processed image full-screen. Minecraft's own world renderer remains OpenGL. The bridge is off by default because readback can affect frame time.

Without either Minecraft capture option, the standalone test window keeps its original 640x480 size, the cube uses back-face culling, and the test texture remains 16x16. The 640x360 texture, 640x360 window, and no-culling pipeline are enabled only when `aethervk.captureMinecraftFrame` or `aethervk.showProcessedMinecraftFrame` is set.

### Optional processed Vulkan output on the Minecraft screen

On the tested Apple Silicon setup, an additional experimental mode can send the fragment-shader result back to Minecraft's OpenGL target:

```bash
gradle -Daethervk.showProcessedMinecraftFrame=true runClient
```

This option also enables the 640x360 source capture. AetherVK queues OpenGL readbacks in three pixel-buffer objects (PBOs), sends completed captures through its Vulkan full-screen sampling path, copies the BGRA8 sRGB swapchain image to CPU memory, then uploads and blits that image over Minecraft's world target. Captures are capped at 60 per second and skip a capture if all PBOs are still busy. A runtime session on MoltenVK 1.2.6 captured 850 frames in about 15 seconds; actual rate depends on the computer and game load. The client log showed no capture errors, Vulkan `VUID` messages, or synchronization hazards, though it did not explicitly confirm validation-layer activation. On readback, AetherVK forces alpha to opaque so a zero alpha value in the captured Minecraft color buffer cannot reveal the separate Vulkan window through the platform compositor. If the surface cannot copy swapchain images or exposes a different format, AetherVK logs why it disabled the screen bridge and leaves Minecraft's normal OpenGL rendering active.

The texture upload fence wait is limited to 250 ms. If it times out, AetherVK logs an error and disables only the Minecraft capture/composition bridge, leaving Minecraft's OpenGL renderer active. For timeout stress checks, the wait can be shortened with `-Daethervk.textureUploadFenceTimeoutNanos=<nanoseconds>`; the default remains 250,000,000 ns.

The processed image currently fills the Vulkan window and is then stretched to fill Minecraft's render target. If those two framebuffers have different aspect ratios, the displayed image is distorted. Keep the Vulkan test window and Minecraft framebuffer at matching aspect ratios when using processed screen output; aspect-preserving letterboxing is a future improvement.

This is a proof of the image round-trip, not a Vulkan renderer for Minecraft: the game still renders the world with OpenGL, this mode performs CPU readback/upload, and custom fragment shaders must use AetherVK's preview interface. It does not load Iris/OptiFine shader packs. Driver behavior, color-space matching, orientation, and frame-time impact still require runtime verification on each supported setup.

## macOS SDK configuration

If the Vulkan SDK installer does not configure `VULKAN_SDK` in the shell that launches your IDE, set it in that environment. You can also explicitly select the loader:

```text
-Daethervk.vulkanLibrary=/absolute/path/to/libvulkan.1.dylib
```

Do not copy random Vulkan `.dylib` files into the Minecraft installation. Use the SDK's documented loader/driver setup.

## Roadmap

1. **0.1 — Vulkan bootstrap:** instance + physical/logical device. Done.
2. **0.2 to 0.9 — Standalone presentation test:** surface, swapchain, image views, command buffers, synchronization, render pass, framebuffers, a clear-and-present test, a first triangle (vertex buffer, graphics pipeline, GLSL shaders), rotation through a push constant, swapchain recreation on resize and a clean shutdown, all in a separate window. Done.
3. **0.3 — Preview render bridge:** `AFTER_LEVEL` captures Minecraft's OpenGL target at 640x360 up to 5 times/s in preview-only mode, uploads pixels to a Vulkan texture, and lets a custom SPIR-V fragment shader process the texture. Optional screen mode captures up to 60 times/s and copies a BGRA8 sRGB swapchain image through CPU memory back to Minecraft's OpenGL target. A runtime session on MoltenVK 1.2.6 reached about 55 captures/s with no reported capture errors, `VUID`s, or synchronization hazards; explicit validation-layer activation was not confirmed in that run. Correct texture colors and world imagery were previously confirmed in the preview; the 60 Hz change still needs visual verification. Minecraft's world renderer remains OpenGL; direct GPU interop and renderer replacement remain future work.
4. **Initial shader-pack inspector:** safely find `shaders/` in folders and ZIPs, list shader source files, and read a bounded `shaders.properties` file. Inspection is complete; preprocessing, program parsing, GLSL compilation, and use in rendering remain future work.
5. **Iris compatibility layer:** implement program/pass scheduling, uniforms, samplers, image formats, shadow passes and G-buffer semantics.
6. **Shader coverage:** test simple packs first, then progressively test BSL, Complementary and Bliss. Compatibility will be feature-by-feature, not guaranteed for every pack.
7. **Later — Windows/Linux:** platform-specific native selection, surface extensions and driver testing.

## Important architecture note

A Vulkan instance/device alone cannot render Minecraft. The difficult part is the renderer bridge: Minecraft 1.21.1 is built around its existing OpenGL renderer and window/context lifecycle. AetherVK must eventually own a compatible presentation path and recreate Minecraft's required world-rendering behavior (terrain, entities, particles, transparency, depth, shadows, post-processing, resource reloads, etc.). Iris shader packs are a substantial runtime contract, not just GLSL files. This project deliberately validates Vulkan first before attempting that larger rewrite.

## License

The starter source is MIT licensed. Third-party shader packs retain their own licenses; AetherVK will load user-provided packs and will not redistribute them.
