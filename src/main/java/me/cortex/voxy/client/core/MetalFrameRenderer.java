package me.cortex.voxy.client.core;

import me.cortex.voxy.client.core.gpu.*;
import me.cortex.voxy.client.core.interop.*;
import me.cortex.voxy.client.core.metal.MetalRenderBackend;
import me.cortex.voxy.client.core.rendering.section.backend.mdic.*;
import me.cortex.voxy.client.core.rendering.util.UploadStream;
import org.joml.Matrix4f;

import java.util.ArrayList;
import java.util.Map;
import java.util.function.Consumer;

/** Complete vanilla frame ordering; the render system supplies its real node/traversal work between opaque and temporal draws. */
public final class MetalFrameRenderer implements AutoCloseable {
    private final MetalRenderBackend backend;
    private final GlMetalFrameBridge bridge;
    private final MetalFrameDepth depthPass;
    private final GpuMDICDrawCalls commands;
    private final GpuMDICTerrain opaque, translucent;
    private final GpuSsao ssao;
    private IGpuTexture depth, color;
    private boolean closed;
    private int developmentCaptures;
    private final String captureSession = Long.toString(System.currentTimeMillis());
    private final java.util.Set<MDICViewport> prepared = java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());

    public MetalFrameRenderer(MetalRenderBackend backend, UploadStream uploads, RenderProperties properties,
                              Map<String, String> faceTints, SSAO.SSAOMode mode) {
        this.backend = backend;
        me.cortex.voxy.tools.MetalDevTiming.setSync(backend::finish);
        me.cortex.voxy.tools.MetalDevTiming.setSplit(backend::submit);
        var owned = new ArrayList<AutoCloseable>();
        try {
            bridge = new GlMetalFrameBridge(backend, properties); owned.add(bridge);
            depthPass = new MetalFrameDepth(backend, properties); owned.add(depthPass);
            commands = new GpuMDICDrawCalls(backend, uploads, properties); owned.add(commands);
            opaque = new GpuMDICTerrain(backend, properties, faceTints, 0x8058, true); owned.add(opaque);
            translucent = new GpuMDICTerrain(backend, properties, faceTints, GpuTextureFormats.BGRA8, true); owned.add(translucent);
            ssao = new GpuSsao(backend, properties, mode); owned.add(ssao);
        } catch (RuntimeException | Error failure) {
            for (int i = owned.size() - 1; i >= 0; i--) {
                try { owned.get(i).close(); } catch (Exception cleanup) { failure.addSuppressed(cleanup); }
            }
            throw failure;
        }
    }

    public void render(MDICViewport viewport, int vanillaDepth, int vanillaColor, int lightmap,
                       IGpuBuffer geometry, IGpuBuffer metadata, Consumer<RenderEncoder> models,
                       Runnable primaryWork, float[] fog, float[] fogColor, float[] fade) {
        render(viewport, vanillaDepth, vanillaColor, lightmap, geometry, metadata, models, primaryWork, fog, fogColor, fade, true);
    }

    public void render(MDICViewport viewport, int vanillaDepth, int vanillaColor, int lightmap,
                       IGpuBuffer geometry, IGpuBuffer metadata, Consumer<RenderEncoder> models,
                       Runnable primaryWork, float[] fog, float[] fogColor, float[] fade, boolean composite) {
        render(viewport, vanillaDepth, vanillaColor, lightmap, null, geometry, metadata, models, primaryWork,
                fog, fogColor, fade, composite, false);
    }

    /**
     * @param neighborLights GL lightmaps of the neighbouring cube faces for Cubism's edge blend, or null
     * @param laterFace  a viewport drawn after another one this frame (Cubism faces). It masks against the vanilla
     *                   depth copied for the first viewport, as the frame's depth now holds the earlier LODs; and the
     *                   retained list may point at geometry that the first viewport's node tick just changed, so only
     *                   the freshly built list is drawn
     */
    public void render(MDICViewport viewport, int vanillaDepth, int vanillaColor, int lightmap, int[] neighborLights,
                       IGpuBuffer geometry, IGpuBuffer metadata, Consumer<RenderEncoder> models,
                       Runnable primaryWork, float[] fog, float[] fogColor, float[] fade, boolean composite, boolean laterFace) {
        if (closed) throw new IllegalStateException("Metal frame renderer is closed");
        long benchmarkStart = Boolean.getBoolean("voxy.dev.lodBenchmark") ? System.nanoTime() : 0;
        // The bridge keeps its depth copy across viewports unless it was just resized (then there is nothing to keep).
        boolean resized = resize(viewport, vanillaDepth, lightmap);
        // (dev timing: stages are measured from here)
        boolean blend = bridge.copyInputs(vanillaDepth, lightmap, neighborLights, !laterFace || resized);
        var neighbors = blend ? bridge.lightNeighbors() : null;
        opaque.setBlendLightmaps(neighbors); translucent.setBlendLightmaps(neighbors);
        opaque.setVanillaDepth(bridge.inputDepth()); translucent.setVanillaDepth(bridge.inputDepth());
        depthPass.prepare(bridge.inputDepth(), depth, color);
        me.cortex.voxy.tools.MetalDevTiming.stage(me.cortex.voxy.tools.MetalDevTiming.Stage.COPY_INPUTS);
        commands.updateScene(viewport);
        if (!SYNC_DRAWS && benchmarkStart == 0) {
            renderDeferred(viewport, vanillaDepth, vanillaColor, geometry, metadata, models, primaryWork, fog, fogColor, fade, composite);
            return;
        }
        // Draw counts are on shared memory and complete after each build. Viewports with nothing to draw (most cube
        // faces with Cubism) skip their draw, SSAO, export and composite passes, each of which waits on the GPU.
        boolean drew = false;
        if (!laterFace && prepared.contains(viewport) && drawCount(viewport, 12) > 0) {
            draw(opaque, GpuMDICTerrain.Layer.OPAQUE, viewport, geometry, models, color);
            drew = true;
        }
        me.cortex.voxy.tools.MetalDevTiming.stage(me.cortex.voxy.tools.MetalDevTiming.Stage.OPAQUE);
        viewport.hiZBuffer.buildMipChain(depth, viewport.width, viewport.height);
        me.cortex.voxy.tools.MetalDevTiming.stage(me.cortex.voxy.tools.MetalDevTiming.Stage.HIZ);
        // GPU uploads, node cleaning and hierarchical traversal are supplied by the owning render system.
        primaryWork.run();
        me.cortex.voxy.tools.MetalDevTiming.stage(me.cortex.voxy.tools.MetalDevTiming.Stage.PRIMARY_WORK);
        commands.build(viewport, metadata, depth);
        prepared.add(viewport);
        me.cortex.voxy.tools.MetalDevTiming.stage(me.cortex.voxy.tools.MetalDevTiming.Stage.BUILD);
        // A later face's new opaque list already contains what the temporal list would add.
        if (drawCount(viewport, laterFace ? 12 : 20) > 0) {
            draw(opaque, laterFace ? GpuMDICTerrain.Layer.OPAQUE : GpuMDICTerrain.Layer.TEMPORAL, viewport, geometry, models, color);
            drew = true;
        }
        me.cortex.voxy.tools.MetalDevTiming.stage(me.cortex.voxy.tools.MetalDevTiming.Stage.TEMPORAL);
        boolean translucentDraws = drawCount(viewport, 16) > 0;
        if (!drew && !translucentDraws && benchmarkStart == 0) return;
        ssao.compute(viewport, bridge.colorTarget(), color, depth, bridge.inputDepth());
        me.cortex.voxy.tools.MetalDevTiming.stage(me.cortex.voxy.tools.MetalDevTiming.Stage.SSAO);
        if (translucentDraws) draw(translucent, GpuMDICTerrain.Layer.TRANSLUCENT, viewport, geometry, models, bridge.colorTarget());
        me.cortex.voxy.tools.MetalDevTiming.stage(me.cortex.voxy.tools.MetalDevTiming.Stage.TRANSLUCENT);
        depthPass.export(depth, bridge.depthTarget());
        me.cortex.voxy.tools.MetalDevTiming.stage(me.cortex.voxy.tools.MetalDevTiming.Stage.EXPORT);
        if (composite) bridge.compositeToTextures(vanillaColor, vanillaDepth, viewport.MVP.invert(new Matrix4f()),
                new Matrix4f(viewport.vanillaProjection).mul(viewport.modelView), fog, fogColor, fade);
        me.cortex.voxy.tools.MetalDevTiming.stage(me.cortex.voxy.tools.MetalDevTiming.Stage.COMPOSITE);
        if (benchmarkStart != 0) me.cortex.voxy.tools.MetalLodBenchmark.frame(viewport, benchmarkStart, System.nanoTime() - benchmarkStart);
        else if (Boolean.getBoolean("voxy.dev.world") && System.getProperty("voxy.dev.existingWorld") == null && viewport.frameId % 240 == 0 && developmentCaptures++ < 48) captureDevelopmentFrame(viewport);

    }

    /**
     * -Dvoxy.metal.syncDraws=true restores the original order: the CPU waits for each viewport's draw-list build and
     * draws it in the same frame. By default each viewport draws the list built on its previous frame, whose results
     * are long finished, and builds the next one without waiting. The CPU and GPU then work in parallel instead of
     * taking turns (with Cubism this happened once per cube face, and the GPU sat idle about half of each frame).
     * Sections that just came into view appear one frame later. The geometry those lists use stays valid because
     * freed geometry is reused only a frame later (BasicAsyncGeometryManager#releaseFrees).
     */
    private static final boolean SYNC_DRAWS = Boolean.getBoolean("voxy.metal.syncDraws");

    private void renderDeferred(MDICViewport viewport, int vanillaDepth, int vanillaColor, IGpuBuffer geometry,
                                IGpuBuffer metadata, Consumer<RenderEncoder> models, Runnable primaryWork,
                                float[] fog, float[] fogColor, float[] fade, boolean composite) {
        // Every draw of the previous list is encoded before this frame's build overwrites the list on the GPU.
        boolean previous = prepared.contains(viewport);
        if (previous) commands.awaitResults(viewport);
        boolean opaqueDraws = previous && viewport.opaqueDraws > 0, translucentDraws = previous && viewport.translucentDraws > 0;
        if (opaqueDraws) draw(opaque, GpuMDICTerrain.Layer.OPAQUE, viewport, geometry, models, color);
        me.cortex.voxy.tools.MetalDevTiming.stage(me.cortex.voxy.tools.MetalDevTiming.Stage.OPAQUE);
        // Occlusion for the next build sees only opaque LODs, as in the original order.
        viewport.hiZBuffer.buildMipChain(depth, viewport.width, viewport.height);
        me.cortex.voxy.tools.MetalDevTiming.stage(me.cortex.voxy.tools.MetalDevTiming.Stage.HIZ);
        boolean visible = opaqueDraws || translucentDraws;
        if (visible) ssao.compute(viewport, bridge.colorTarget(), color, depth, bridge.inputDepth());
        me.cortex.voxy.tools.MetalDevTiming.stage(me.cortex.voxy.tools.MetalDevTiming.Stage.SSAO);
        if (translucentDraws) draw(translucent, GpuMDICTerrain.Layer.TRANSLUCENT, viewport, geometry, models, bridge.colorTarget());
        me.cortex.voxy.tools.MetalDevTiming.stage(me.cortex.voxy.tools.MetalDevTiming.Stage.TRANSLUCENT);
        primaryWork.run();
        me.cortex.voxy.tools.MetalDevTiming.stage(me.cortex.voxy.tools.MetalDevTiming.Stage.PRIMARY_WORK);
        commands.build(viewport, metadata, depth, false);
        prepared.add(viewport);
        me.cortex.voxy.tools.MetalDevTiming.stage(me.cortex.voxy.tools.MetalDevTiming.Stage.BUILD);
        if (!visible) return;
        depthPass.export(depth, bridge.depthTarget());
        me.cortex.voxy.tools.MetalDevTiming.stage(me.cortex.voxy.tools.MetalDevTiming.Stage.EXPORT);
        if (composite) bridge.compositeToTextures(vanillaColor, vanillaDepth, viewport.MVP.invert(new Matrix4f()),
                new Matrix4f(viewport.vanillaProjection).mul(viewport.modelView), fog, fogColor, fade);
        me.cortex.voxy.tools.MetalDevTiming.stage(me.cortex.voxy.tools.MetalDevTiming.Stage.COMPOSITE);
    }

    private void captureDevelopmentFrame(MDICViewport viewport) {
        var client = net.minecraft.client.Minecraft.getInstance();
        if (!net.fabricmc.loader.api.FabricLoader.getInstance().isDevelopmentEnvironment()
                || !client.gameDirectory.toPath().toAbsolutePath().normalize().getFileName().toString().equals("run-metal-263"))
            throw new IllegalStateException("Metal frame capture requires the isolated development client");
        byte[] pixels = backend.readPixelsRGBA8(bridge.colorTarget(), 0, 0, viewport.width, viewport.height);
        var image = new java.awt.image.BufferedImage(viewport.width, viewport.height, java.awt.image.BufferedImage.TYPE_INT_ARGB);
        int colored = 0;
        for (int y = 0; y < viewport.height; y++) for (int x = 0; x < viewport.width; x++) {
            int i = (y * viewport.width + x) * 4;
            int rgba = (pixels[i + 3] & 255) << 24 | (pixels[i] & 255) << 16 | (pixels[i + 1] & 255) << 8 | pixels[i + 2] & 255;
            if ((rgba >>> 24) != 0) colored++;
            image.setRGB(x, viewport.height - 1 - y, rgba);
        }
        long counts = ((me.cortex.voxy.client.core.metal.MetalBuffer)viewport.drawCountCallBuffer).getContentsPtr();
        me.cortex.voxy.common.Logger.info("Metal world frame=" + viewport.frameId + " opaque=" + org.lwjgl.system.MemoryUtil.memGetInt(counts + 12)
                + " translucent=" + org.lwjgl.system.MemoryUtil.memGetInt(counts + 16) + " temporal=" + org.lwjgl.system.MemoryUtil.memGetInt(counts + 20)
                + " LOD pixels=" + colored + " GPU buffers MiB=" + (backend.getBufferTotalSize() >> 20)
                + " GPU textures MiB=" + (backend.getTextureEstimatedTotalSize() >> 20));
        try {
            var directory = client.gameDirectory.toPath().resolve("screenshots/metal-native/" + captureSession);
            java.nio.file.Files.createDirectories(directory);
            javax.imageio.ImageIO.write(image, "png", directory.resolve("frame-" + viewport.frameId + ".png").toFile());
        } catch (java.io.IOException failure) { throw new java.io.UncheckedIOException(failure); }
    }

    /** True when the last build of this viewport produced no opaque, translucent or temporal draws. */
    public static boolean lastBuildEmpty(MDICViewport viewport) {
        // Without the wait the newest build is still running; this is the last one with visible results.
        if (!viewport.drawsHostVisible) return viewport.opaqueDraws == 0 && viewport.translucentDraws == 0 && viewport.temporalDraws == 0;
        return drawCount(viewport, 12) == 0 && drawCount(viewport, 16) == 0 && drawCount(viewport, 20) == 0;
    }

    /** A draw count written by the last build of this viewport (opaque +12, translucent +16, temporal +20); -1 if not host-visible. */
    private static int drawCount(MDICViewport viewport, int offset) {
        if (viewport.drawCountCallBuffer instanceof me.cortex.voxy.client.core.metal.MetalBuffer counts) {
            return org.lwjgl.system.MemoryUtil.memGetInt(counts.getContentsPtr() + offset);
        }
        return -1;
    }

    private void draw(GpuMDICTerrain renderer, GpuMDICTerrain.Layer layer, MDICViewport viewport, IGpuBuffer geometry,
                      Consumer<RenderEncoder> models, IGpuTexture output) {
        renderer.render(layer, viewport, commands, geometry, models, bridge.lightmap(), RenderPassDesc.builder(viewport.width, viewport.height)
                .addColorAttachment(output, 0, RenderPassDesc.LoadAction.LOAD, RenderPassDesc.StoreAction.STORE, 0, 0, 0, 0)
                .depthAttachment(depth, 0, RenderPassDesc.LoadAction.LOAD, RenderPassDesc.StoreAction.STORE, 0).build());
    }

    private boolean resize(MDICViewport viewport, int vanillaDepth, int lightmap) {
        int[] source = GlMetalFrameBridge.textureSize(vanillaDepth), lighting = GlMetalFrameBridge.textureSize(lightmap);
        // The viewport may be smaller than the Minecraft target (LOD resolution); the bridge scales across the difference.
        if (viewport.width > source[0] || viewport.height > source[1]) throw new IllegalArgumentException("Metal viewport is larger than the Minecraft target");
        if (depth != null && depth.getWidth() == viewport.width && depth.getHeight() == viewport.height) {
            return bridge.resize(viewport.width, viewport.height, lighting[0], lighting[1]);
        }
        IGpuTexture replacementDepth = backend.createTexture(), replacementColor = backend.createTexture();
        try {
            replacementDepth.store(0x8cac, 1, viewport.width, viewport.height);
            replacementColor.store(0x8058, 1, viewport.width, viewport.height);
            bridge.resize(viewport.width, viewport.height, lighting[0], lighting[1]);
            backend.finish();
        } catch (RuntimeException | Error failure) { replacementColor.free(); replacementDepth.free(); throw failure; }
        if (depth != null) depth.free(); if (color != null) color.free();
        depth = replacementDepth; color = replacementColor;
        return true;
    }

    @Override public void close() {
        if (closed) return;
        backend.finish(); ssao.close(); translucent.close(); opaque.close(); commands.close(); depthPass.close(); bridge.close();
        if (depth != null) depth.free(); if (color != null) color.free();
        prepared.clear(); closed = true;
    }
}
