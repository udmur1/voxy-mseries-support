# Cubism compatibility

These changes make the experimental Voxy Metal port work with [Cubism](https://github.com/CoolpickB/Cubism), the mod that turns the overworld into a cube planet. Cubism ships its own Voxy integration: mixins that draw Voxy once per cube face, each face with its own bound store, distance ring, viewport, wedge clip and lightmaps. That integration targets upstream Voxy 0.2.20-beta and its OpenGL pipeline. Against the unmodified Metal port it either crashed or ran without effect.

No Cubism changes are needed. Use the released Cubism jar.

## What was broken

| Problem | Effect with the unmodified Metal port |
| --- | --- |
| `LightMapHelper.LM_SAMPLER` was renamed | Cubism's `@Shadow` failed, and the mixin config is `required`, so the game crashed when the class loaded |
| `AsyncNodeManager.tick(GlBuffer, …)` and `NodeCleaner.tick(GlBuffer)` became `IGpuBuffer` | Cubism's `@WrapOperation` targets in `AbstractRenderPipeline.innerPrimaryWork` no longer matched |
| `UploadStream.INSTANCE` and `upload(GlBuffer, long, long)` were removed | `NoSuchFieldError` / `NoSuchMethodError` from Cubism's section renderer mixin |
| `new StreamedBoundStore()` always allocated a GL buffer | Cubism's per-face stores could not be read by the Metal bound renderer |
| The Metal path called `BoundRenderer.render` and `RenderDistanceTracker.setCenterAndProcess` from `MetalWorldRenderer` | Cubism's per-face store and ring hooks in `VoxyRenderSystem.renderOpaque` never fired, so LODs drew over loaded chunks of other faces |
| The Metal scene uniform was zero past byte 96 | Cubism's patched GLSL (which the Metal pipeline also compiles) read a zero wedge and discarded most LOD fragments |
| Cubism's patched fragment shader samples lightmaps at bindings 10–14 | Unbound in the Metal pass |
| Per-face depth, "later face" ordering | Cubism does these in GL-only pipeline code, using GL 4.5 calls that macOS lacks (`glGetTextureLevelParameteri` aborts the JVM) |

## What changed

- **Binary compatibility with upstream 0.2.20-beta**, for every member Cubism uses: `LightMapHelper.LM_SAMPLER`, `UploadStream.INSTANCE` (created eagerly only when the OpenGL backend is selected), `UploadStream.upload(GlBuffer, long, long)`, `AsyncNodeManager.tick(GlBuffer, NodeCleaner)` and `NodeCleaner.tick(GlBuffer)`. The GL pipeline calls the `GlBuffer` overloads again, so Cubism's hooks match.
- **`StreamedBoundStore`**: the no-argument constructor allocates on the active Metal backend when there is one. The Metal world renderer frees those stores before its backend shuts down, and `free()` is idempotent, so Cubism's own later `free()` is harmless.
- **`VoxyRenderSystem.renderOpaque`**: in Metal mode it calls `BoundRenderer.render` and `RenderDistanceTracker.setCenterAndProcess` itself, as the GL path does, so Cubism's `@ModifyArg` / `@WrapOperation` hooks apply.
- **`CubismCompat`** (soft, reflective link; nothing happens without Cubism): reads Cubism's per-face state (`VoxyFaces.laterFace()`, `VoxyFaces.region(viewport)`, `FaceLightmaps.neighbors(...)`). If Cubism's internals change, it logs once and Voxy renders as if Cubism were absent.
- **Metal frame**:
  - The wedge region is written at byte 96 of the scene uniform.
  - The face's lightmap and the four neighbour lightmaps (copied through the IOSurface bridge) are bound at slots 10–14.
  - Later faces reuse the first face's vanilla depth copy instead of the frame depth that already holds earlier faces' LODs. Without the reuse, each face would treat the other faces' LODs as terrain.
  - Later faces skip the node and cleaner ticks and draw only their freshly built list, matching Cubism's GL behaviour.
- **Experimental world prompt**: vanilla asks for a backup every time an experimental world (any Cubism planet) opens. Voxy now opens it as if "I Know What I'm Doing!" was pressed. Set `skipExperimentalWorldWarning` to `false` in Voxy's config to get the prompt back. Old pre-1.16 customized worlds still prompt.
- **Dev tooling**: `-PmetalDevWorldPreset=cubism:cube` creates the acceptance world from a world preset. `-PmetalDevCameraPath="cmd|cmd|…"` replaces the camera stops and screenshots each stop.
- **Dev dependencies** follow Cubism's: Fabric Loader 0.20.1, Fabric API 0.165.0+26.3, Sodium mc26.3-0.9.3. Cubism requires Loader ≥ 0.20.1.
- **Sodium 0.9.3**: Sodium changed `ShaderChunkRenderer.begin`/`end`. Voxy's LOD draw hook matches `end` by name, so it works on 0.9.2 and 0.9.3.
- **Iris 1.12**: Iris replaced the uniform and pipeline API that Voxy's shader-pack integration uses. With Iris 1.12 or newer, Voxy's Iris mixins are not applied and the shader-pack pipeline stays off; Voxy still compiles against Iris 1.11.7. (Cubism 0.4.0 itself does not load with Iris 1.12 yet: its `IrisShadowRendererMixin` fails.)

## Performance with Cubism

With Cubism, Voxy draws every cube face each frame. On this port each Metal submit used to wait for the GPU, so the cost multiplied by six:

- `MetalRenderBackend.submit()` no longer waits for the GPU; `finish()` and fences still do wherever the CPU reads GPU results. `-Dvoxy.metal.syncSubmit=true` restores the old behaviour.
- A later cube face whose last build drew nothing is skipped except every 4th frame (it may appear up to 4 frames late when it comes into view). The first face of a frame always renders.
- Faces with no draws skip their draw, SSAO, export and composite passes; lightmaps are copied to Metal once per frame; model uploads tick once per frame.

- GL/Metal handoffs in the frame bridge use Apple's IOSurface interop pattern (`glFlush` before Metal reads GL results, Metal `waitUntilScheduled` before GL reads Metal results) instead of draining the GPU with `glFinish` and `waitUntilCompleted`. `-Dvoxy.metal.strictInteropSync=true` restores the old behaviour.

- **No GPU wait per face.** A Metal System Trace showed the GPU idle about half of each frame: the CPU waited for every face's draw-list build before drawing it, so CPU and GPU took turns. Each face now draws the list built on its previous frame (finished long ago) and builds the next one without waiting. Freed LOD geometry is reused only after one more applied update batch, so those lists stay valid. Newly visible sections appear one frame later. `-Dvoxy.metal.syncDraws=true` restores the old order. Measured in the dev client on a copy of a Cubism world at 3456×2168, render distance 14, LOD distance 128 chunks: Voxy's time per frame went from about 20 ms to about 10 ms at ground level.
- Each cube face used to wait for the GPU five times: after the draw-list prep, after the draw-list build, and before each of the three terrain layers. It now waits once, after the build, because only the build writes what the CPU reads.
- **LOD resolution** (Voxy settings, Metal only): renders the LODs at 100%, 75%, 50% or 25% of the screen resolution and upscales them in the composite. Vanilla chunks stay at full resolution. The vanilla depth is downsampled with nearest sampling, and the LOD colour and depth are upscaled the same way, so LOD edges look blockier at lower settings. On a 3456×2168 screen 75% is about 2592×1626 and 50% is 1728×1084.

The async submit, empty-face skipping, interop change, LOD resolution and the reduced GPU waits were not run in game.

## Tested

Apple Silicon, macOS, released Cubism 0.3.0 (built from `CoolpickB/Cubism` at `e7bda9c`, unmodified) in the isolated `run-metal-263` client:

```sh
./gradlew runMetalClient -PmetalDevWorld -PmetalDevWorldPreset=cubism:cube \
  "-PmetalDevCameraPath=tp @s ~ ~25 ~ 0 15|tp @s ~ ~ ~ 90 15|tp @s ~ ~350 ~ 45 50|tp @s ~150 ~ ~150 135 40|tp @s ~ ~ ~ -45 40"
```

- No mixin failures, crashes or Cubism shader-patch warnings. LODs render on several faces per frame (several viewports with non-zero draws in the same frame).
- From space the top face's LODs end in a clean square at the cube edge, and neighbouring faces wrap over the edges.
- LOD off/on, window resize, and world disconnect/reopen all work. Every shutdown logs `Metal world resources released: buffers=0, textures=0`.
- Cubism also compiles against this fork's jar with no source changes.
- `testMetalFrameFlow testMetalFrameBridge testMetalTerrain testMetalTerrainIOSurface testMetalBounds testMetalNodeCleaner testMetalTraversal testMetalStreams testMetalMDIC` pass with `MTL_DEBUG_LAYER=1`.

## Not tested

- Iris shader packs with Cubism (the Metal port does not support Iris shader packs).
- Survival play over long sessions, multiplayer servers, and the Nether cube.
- Visual comparison of the light blend across cube edges against Cubism on upstream (GL) Voxy.
- The OpenGL backend with Cubism. It is not available on macOS, and Cubism's own GL path needs GL 4.5.
