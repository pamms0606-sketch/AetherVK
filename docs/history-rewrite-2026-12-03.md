# History rewrite of 2026-12-03

On 2026-12-03 the messages of 20 commits on `main` were translated from Spanish to English, at the
project owner's request. Only the commit messages changed: every rewritten commit has the same file
tree, author and author date as the original. The 23 earlier commits (up to `00cdda7`) were already in
English and kept their hashes.

`main` moved from `e411bc6` to `86035af` (pushed with `--force-with-lease`).

If an old hash appears in notes, issues or messages, use this table to find the current commit.
To update an existing clone: `git fetch && git reset --hard origin/main` (save uncommitted work first).
A branch based on an old commit can be moved with `git rebase --onto <new> <old> <branch>`.

| Old | New | Message |
|---|---|---|
| `709d87b` | `092b755` | Driver log: loader and VK_KHR_driver_properties |
| `badd4e2` | `b9f1cc4` | Per-swapchain-image depth buffer and resize fixes (Nexus) |
| `6498f24` | `8343365` | Log cleanup: remove DEBUG, keep selected format/alpha/color space |
| `2da6421` | `354c199` | P1: standalone/ application (cube without Minecraft, run.sh per driver) |
| `bb12263` | `4d66c68` | OpenGL -> Vulkan -> OpenGL bridge (capture, readback, custom shader) and standalone S0-S5 refactor |
| `861009f` | `fba55a6` | Code review fixes: jarJar, large shaders, readback, depth, GPU and bridge |
| `78785fb` | `a2d1bfa` | Window test mode and automatic exit (opt-in) |
| `6dde105` | `efef8cd` | Repo: ignore logs and local files; track examples/ and capabilities.sh |
| `623f526` | `313032d` | Bridge: per-second stats and lower latency (67 -> 34 ms) |
| `60d5c70` | `903ab23` | P5: offscreen bridge rendering (no acquire/present or test window vsync) |
| `3056dee` | `31491eb` | Full-resolution bridge by default (configurable) |
| `6274639` | `74a22e0` | GPU interop step 2: IOSurface + GL_TEXTURE_RECTANGLE texture (opt-in) |
| `be97084` | `08f654e` | GPU interop step 3: VkImage imported from an IOSurface (VK_EXT_metal_objects, opt-in) |
| `fa46db9` | `3c67d4a` | GPU interop step 4: IOSurface bridge without CPU copies (opt-in, MoltenVK) |
| `beb674d` | `c13eeae` | Enable GPU interop by default in the bridge (macOS), with automatic CPU fallback |
| `958dcba` | `14af1e5` | README: describe the bridge accurately (Vulkan post-processing composited over OpenGL), GPU interop and measurements |
| `2bb31f0` | `d405cd5` | Bridge: do not recreate the hidden window's swapchain in offscreen mode |
| `b42cae1` | `437fbe1` | Unify duplicated Vulkan code between the mod and standalone/ in common/ |
| `9154174` | `424688b` | windowTest keeps the hidden window hidden in bridge mode; BGRA placeholder texture with correct colors |
| `e411bc6` | `86035af` | Stall log: report 100 ms or more between frames (mod and standalone) |
