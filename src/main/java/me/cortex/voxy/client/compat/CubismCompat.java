package me.cortex.voxy.client.compat;

import me.cortex.voxy.client.core.rendering.Viewport;
import me.cortex.voxy.common.Logger;
import net.fabricmc.loader.api.FabricLoader;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/**
 * Soft link to the Cubism mod's Voxy integration (dev.cubism.client.compat.voxy.VoxyFaces).
 *
 * Cubism draws Voxy once per cube face and steers each draw through mixins into the OpenGL pipeline (per-face bound
 * stores, rings, depth, viewports and patched GLSL). Most of those hooks also reach the Metal renderer, because it
 * shares the bound store, ring tracker, viewport selector and GLSL loader. The rest live in GL-only classes, so the
 * Metal renderer asks Cubism for the same per-face state here. Cubism's own GL helpers (e.g. its depth copy) use
 * OpenGL 4.5, which macOS lacks, so the Metal renderer only reads Cubism's state and never calls them. Every lookup fails soft: without Cubism, or if its
 * internals change, Voxy renders as it would without it.
 */
public final class CubismCompat {
    private CubismCompat() {}

    private static final boolean LOADED = FabricLoader.getInstance().isModLoaded("cubism");
    private static boolean resolved, broken;
    private static MethodHandle active, laterFace, region, currentFace, neighbors;

    /** Pass-all region, as Cubism itself uploads when no cube is active. */
    private static final float[] PASS_ALL = {0.0F, -1.0E9F, 0.0F, 1.0E9F, 0.0F, 0.0F, 0.0F, 0.0F};

    public static boolean isLoaded() {
        return LOADED;
    }

    private static boolean ready() {
        if (!LOADED || broken) return false;
        if (resolved) return true;
        resolved = true;
        try {
            var loader = CubismCompat.class.getClassLoader();
            var lookup = MethodHandles.publicLookup();
            Class<?> faces = Class.forName("dev.cubism.client.compat.voxy.VoxyFaces", true, loader);
            Class<?> seam = Class.forName("dev.cubism.client.compat.sodium.SeamFaces", true, loader);
            active = lookup.findStatic(faces, "active", MethodType.methodType(boolean.class));
            laterFace = lookup.findStatic(faces, "laterFace", MethodType.methodType(boolean.class));
            region = lookup.findStatic(faces, "region", MethodType.methodType(float[].class, Viewport.class));
            currentFace = lookup.findStatic(seam, "currentFace", MethodType.methodType(int.class));
            try {
                Class<?> view = Class.forName("com.mojang.renderpearl.api.textures.GpuTextureView", false, loader);
                Class<?> lightmaps = Class.forName("dev.cubism.client.render.FaceLightmaps", true, loader);
                neighbors = lookup.findStatic(lightmaps, "neighbors", MethodType.methodType(view.arrayType(), int.class, view));
            } catch (ReflectiveOperationException | LinkageError missing) {
                // Only the blend of light across face edges is lost.
                Logger.warn("Cubism found, but its face lightmaps are not reachable; Voxy Metal will not blend light across cube edges");
            }
            Logger.info("Cubism detected: Voxy Metal renders each cube face with Cubism's per-face state");
            return true;
        } catch (ReflectiveOperationException | LinkageError failure) {
            broken = true;
            Logger.error("Cubism found, but its Voxy integration could not be linked; Voxy Metal ignores the cube", failure);
            return false;
        }
    }

    private static void fail(Throwable failure) {
        broken = true;
        Logger.error("Cubism's Voxy integration failed; Voxy Metal now ignores the cube", failure);
    }

    /** True while Cubism draws Voxy per cube face. */
    public static boolean active() {
        if (!ready()) return false;
        try { return (boolean) active.invokeExact(); } catch (Throwable failure) { fail(failure); return false; }
    }

    /**
     * True for every face drawn after the first in a frame. The first face ticks the node manager and cleaner, and a
     * later face draws only the list it builds after that, as Cubism arranges for the GL pipeline.
     */
    public static boolean laterFace() {
        if (!ready()) return false;
        try { return (boolean) laterFace.invokeExact(); } catch (Throwable failure) { fail(failure); return false; }
    }

    /**
     * The 8 floats that Cubism's patched scene block expects at byte 96 (cubismRegion, cubismTies), or null when the
     * shaders are not patched. With Cubism loaded but no cube active this is a region that keeps every fragment.
     */
    public static float[] region(Viewport<?> viewport) {
        if (!LOADED) return null;
        if (!ready()) return PASS_ALL;
        try { return (float[]) region.invoke(viewport); } catch (Throwable failure) { fail(failure); return PASS_ALL; }
    }

    /**
     * GL texture ids of the lightmaps of the faces across +X, -X, +Z and -Z of the face drawing now, which Cubism's
     * patched fragment shader blends toward at the edges. Null when there are none to blend.
     */
    public static int[] neighborLightmaps() {
        if (!ready() || neighbors == null) return null;
        try {
            if (!(boolean) active.invokeExact()) return null;
            int face = (int) currentFace.invokeExact();
            var own = net.minecraft.client.Minecraft.getInstance().gameRenderer.levelLightmap();
            Object[] views = (Object[]) neighbors.invoke(face, own);
            if (views == null || views.length < 4) return null;
            int[] ids = new int[4];
            for (int i = 0; i < 4; i++) {
                var view = (com.mojang.renderpearl.api.textures.GpuTextureView) views[i];
                ids[i] = ((com.mojang.renderpearl.backend.opengl.GlTexture) view.texture()).glId();
            }
            return ids;
        } catch (Throwable failure) {
            neighbors = null;
            Logger.error("Cubism face lightmaps failed; Voxy Metal stops blending light across cube edges", failure);
            return null;
        }
    }
}
