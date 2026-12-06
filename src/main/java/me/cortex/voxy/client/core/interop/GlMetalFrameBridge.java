package me.cortex.voxy.client.core.interop;

import me.cortex.voxy.client.core.RenderProperties;
import me.cortex.voxy.client.core.gpu.IGpuTexture;
import me.cortex.voxy.client.core.metal.MetalRenderBackend;
import org.joml.Matrix4fc;
import org.lwjgl.system.MemoryStack;

import static org.lwjgl.opengl.GL11C.*;
import static org.lwjgl.opengl.GL12C.GL_CLAMP_TO_EDGE;
import static org.lwjgl.opengl.GL13C.*;
import static org.lwjgl.opengl.GL14C.*;
import static org.lwjgl.opengl.GL20C.*;
import static org.lwjgl.opengl.GL30C.*;
import static org.lwjgl.opengl.GL31C.GL_TEXTURE_RECTANGLE;
import static org.lwjgl.opengl.GL31C.GL_TEXTURE_BINDING_RECTANGLE;
import static org.lwjgl.opengl.GL33C.*;

/** GL 3.3 frame handoff. Every mutation is restored so RenderPearl's cached GL state stays valid. */
public final class GlMetalFrameBridge implements AutoCloseable {
    private final MetalRenderBackend backend;
    private final RenderProperties properties;
    private final int copyProgram, compositeProgram, vao, framebuffer, sampler;
    private boolean closed;
    private Surface depthInput, lightInput, colorOutput, depthOutput;
    /**
     * With Cubism, Metal copies of lightmaps keyed by GL texture id. Six cube faces share six lightmaps, so each is
     * copied once per frame; a later face whose lightmaps are all copied needs no GL work and no glFinish.
     */
    private final it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap<Surface> lightCache = new it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap<>();
    private final it.unimi.dsi.fastutil.ints.IntOpenHashSet lightCopiedThisFrame = new it.unimi.dsi.fastutil.ints.IntOpenHashSet();
    /** The face's own lightmap, then +X, -X, +Z, -Z neighbours, from the cache; null outside the Cubism path. */
    private Surface[] faceLights;

    private static final String VERTEX = """
            #version 330 core
            out vec2 uv;
            void main() {
                vec2 p = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
                uv = p;
                gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
            }
            """;
    private static final String COPY = """
            #version 330 core
            uniform sampler2D sourceTexture;
            in vec2 uv;
            out vec4 color;
            void main() { color = textureLod(sourceTexture, uv, 0.0); }
            """;
    private static final String COMPOSITE = """
            #version 330 core
            uniform sampler2DRect lodColor;
            uniform sampler2DRect lodDepth;
            uniform mat4 inverseVoxy;
            uniform mat4 vanilla;
            uniform vec4 fogParameters;
            uniform vec4 fogColor;
            uniform vec4 fadeParameters;
            in vec2 uv;
            out vec4 color;
            void main() {
                vec2 pixel = uv * vec2(textureSize(lodDepth));
                float depth = texture(lodDepth, pixel).r;
                if (depth == 0.0 || depth == 1.0) discard;
                vec3 ndc = vec3(uv * 2.0 - 1.0, depth);
                #ifndef USE_ZERO_ONE_DEPTH
                ndc.z = depth * 2.0 - 1.0;
                #endif
                vec4 view = inverseVoxy * vec4(ndc, 1.0);
                vec3 point = view.xyz / view.w;
                vec4 clip = vanilla * vec4(point, 1.0);
                float projected = clip.z / clip.w;
                #ifndef USE_ZERO_ONE_DEPTH
                projected = projected * 0.5 + 0.5;
                #endif
                const float margin = 2.0 / 16777215.0;
                #ifdef USE_REVERSE_Z
                projected = max(margin, projected);
                #else
                projected = min(1.0 - margin, projected);
                #endif
                gl_FragDepth = gl_DepthRange.diff * projected + gl_DepthRange.near;
                color = texture(lodColor, pixel);
                if (color.a == 0.0) discard;
                float fog = clamp(length(point) * fogParameters.x + fogParameters.y, 0.0, fogParameters.z);
                color.rgb = mix(color.rgb, fogColor.rgb, fog * fogColor.a);
                if (fadeParameters.x > 0.0) {
                    float distance = fadeParameters.x > 1.5 ? length(point) : length(point.xz);
                    color.a *= 1.0 - clamp(distance * fadeParameters.z + fadeParameters.y, 0.0, 1.0);
                }
            }
            """;

    public GlMetalFrameBridge(MetalRenderBackend backend, RenderProperties properties) {
        this.backend = backend;
        this.properties = properties;
        int copy = 0, composite = 0, vertexArray = 0, fbo = 0, sampling = 0;
        try (var state = new State()) {
            try {
                copy = program(COPY);
                String defines = (properties.isZero2One() ? "#define USE_ZERO_ONE_DEPTH\n" : "")
                        + (properties.isReverseZ() ? "#define USE_REVERSE_Z\n" : "");
                composite = program(COMPOSITE.replace("#version 330 core\n", "#version 330 core\n" + defines));
                vertexArray = glGenVertexArrays(); fbo = glGenFramebuffers(); sampling = glGenSamplers();
                glSamplerParameteri(sampling, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
                glSamplerParameteri(sampling, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
                glSamplerParameteri(sampling, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
                glSamplerParameteri(sampling, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
                glSamplerParameteri(sampling, GL_TEXTURE_COMPARE_MODE, GL_NONE);
            } catch (RuntimeException | Error failure) {
                if (copy != 0) glDeleteProgram(copy); if (composite != 0) glDeleteProgram(composite);
                if (vertexArray != 0) glDeleteVertexArrays(vertexArray); if (fbo != 0) glDeleteFramebuffers(fbo);
                if (sampling != 0) glDeleteSamplers(sampling);
                throw failure;
            }
        }
        copyProgram = copy; compositeProgram = composite; vao = vertexArray; framebuffer = fbo; sampler = sampling;
    }

    /** Allocate replacements before releasing the previous complete frame. */
    public boolean resize(int width, int height, int lightWidth, int lightHeight) {
        if (closed) throw new IllegalStateException("Frame bridge is closed");
        if (width <= 0 || height <= 0 || lightWidth <= 0 || lightHeight <= 0) throw new IllegalArgumentException("Invalid frame size");
        if (depthInput != null && depthInput.bridge.width() == width && depthInput.bridge.height() == height
                && lightInput.bridge.width() == lightWidth && lightInput.bridge.height() == lightHeight) return false;
        backend.finish(); glFinish();
        Surface input = null, light = null, color = null, depth = null;
        try (var state = new State()) {
            try {
                input = new Surface(width, height, IOSurfaceBridge.IOSurfaceFormat.R32F);
                light = new Surface(lightWidth, lightHeight, IOSurfaceBridge.IOSurfaceFormat.BGRA8);
                color = new Surface(width, height, IOSurfaceBridge.IOSurfaceFormat.BGRA8);
                depth = new Surface(width, height, IOSurfaceBridge.IOSurfaceFormat.R32F);
            } catch (RuntimeException | Error failure) {
                if (depth != null) depth.close(); if (color != null) color.close();
                if (light != null) light.close(); if (input != null) input.close();
                throw failure;
            }
            releaseSurfaces();
            depthInput = input; lightInput = light; colorOutput = color; depthOutput = depth;
        }
        return true;
    }

    public IGpuTexture inputDepth() { requireFrame(); return depthInput.bridge.asGpuTexture(); }
    public IGpuTexture lightmap() { requireFrame(); return (faceLights != null ? faceLights[0] : lightInput).bridge.asGpuTexture(); }
    public IGpuTexture colorTarget() { requireFrame(); return colorOutput.bridge.asGpuTexture(); }
    public IGpuTexture depthTarget() { requireFrame(); return depthOutput.bridge.asGpuTexture(); }

    /** The neighbour lightmaps copied by the last {@link #copyInputs(int, int, int[])} that returned true. */
    public IGpuTexture[] lightNeighbors() {
        requireFrame();
        if (faceLights == null) throw new IllegalStateException("No neighbour lightmaps were copied");
        var out = new IGpuTexture[faceLights.length - 1];
        for (int i = 0; i < out.length; i++) out[i] = faceLights[i + 1].bridge.asGpuTexture();
        return out;
    }

    /** Called before Metal starts a new frame. Source textures are ordinary Minecraft GL_TEXTURE_2D textures. */
    public void copyInputs(int sourceDepth, int sourceLightmap) {
        copyInputs(sourceDepth, sourceLightmap, null);
    }

    /**
     * Also copies the given neighbour lightmaps (GL texture ids) when they match the size of the main lightmap.
     * Returns whether they were copied, in which case {@link #lightNeighbors()} holds them.
     */
    public boolean copyInputs(int sourceDepth, int sourceLightmap, int[] neighborLightmaps) {
        return copyInputs(sourceDepth, sourceLightmap, neighborLightmaps, true);
    }

    /**
     * With {@code copyDepth} false the input depth keeps the previous copy: several viewports drawing into one frame
     * (Cubism's cube faces) must all mask against the terrain from before the first one composited its LODs.
     */
    public boolean copyInputs(int sourceDepth, int sourceLightmap, int[] neighborLightmaps, boolean copyDepth) {
        requireFrame();
        faceLights = null;
        int[] lights = neighborLightmaps == null ? null : lightIds(sourceLightmap, neighborLightmaps);
        if (lights != null && cacheMatches(lights)) {
            if (copyDepth) {
                lightCopiedThisFrame.clear();
                if (lightCache.size() > 16) { backend.finish(); lightCache.values().forEach(Surface::close); lightCache.clear(); }
            }
            boolean pending = copyDepth;
            for (int id : lights) pending |= !lightCopiedThisFrame.contains(id);
            if (pending) {
                // Metal may still read the depth input of the previous face; cached lightmaps copied this frame are never rewritten.
                if (copyDepth) metalBeforeGl();
                try (var state = new State()) {
                    rasterState(); glDisable(GL_DEPTH_TEST); glDisable(GL_BLEND); glDepthMask(false);
                    glUseProgram(copyProgram); glUniform1i(glGetUniformLocation(copyProgram, "sourceTexture"), 0);
                    if (copyDepth) copy(sourceDepth, depthInput);
                    for (int id : lights) {
                        if (!lightCopiedThisFrame.add(id)) continue;
                        Surface surface = lightCache.get(id);
                        if (surface == null) {
                            surface = new Surface(lightInput.bridge.width(), lightInput.bridge.height(), IOSurfaceBridge.IOSurfaceFormat.BGRA8);
                            lightCache.put(id, surface);
                        }
                        copy(id, surface);
                    }
                    glBeforeMetal();
                }
            }
            faceLights = new Surface[lights.length];
            for (int i = 0; i < lights.length; i++) faceLights[i] = lightCache.get(lights[i]);
            return true;
        }
        metalBeforeGl();
        try (var state = new State()) {
            rasterState(); glDisable(GL_DEPTH_TEST); glDisable(GL_BLEND); glDepthMask(false);
            glUseProgram(copyProgram); glUniform1i(glGetUniformLocation(copyProgram, "sourceTexture"), 0);
            if (copyDepth) copy(sourceDepth, depthInput);
            copy(sourceLightmap, lightInput);
            // GL readers of last frame and GL writers of this frame come before Metal uses shared storage.
            glBeforeMetal();
        }
        return false;
    }

    private static int[] lightIds(int own, int[] neighbors) {
        int[] ids = new int[neighbors.length + 1];
        ids[0] = own;
        System.arraycopy(neighbors, 0, ids, 1, neighbors.length);
        return ids;
    }

    /** Every lightmap is a real texture of the main lightmap's size, so the cached surfaces fit it. */
    private boolean cacheMatches(int[] sources) {
        int width = lightInput.bridge.width(), height = lightInput.bridge.height();
        for (int source : sources) {
            if (source == 0) return false;
            Surface cached = lightCache.get(source);
            if (cached != null && lightCopiedThisFrame.contains(source)) continue;
            int[] size = textureSize(source);
            if (size[0] != width || size[1] != height) return false;
        }
        return true;
    }

    private void releaseLightCache() {
        lightCache.values().forEach(Surface::close);
        lightCache.clear(); lightCopiedThisFrame.clear(); faceLights = null;
    }

    private void copy(int source, Surface target) {
        if (source == 0) throw new IllegalArgumentException("Missing Minecraft input texture");
        glActiveTexture(GL_TEXTURE0); glBindTexture(GL_TEXTURE_2D, source); glBindSampler(0, sampler);
        int sourceWidth = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_WIDTH), sourceHeight = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_HEIGHT);
        // Depth may be downsampled into a smaller input (LOD resolution): the copy samples by uv with NEAREST filtering,
        // so each LOD pixel takes one real vanilla depth value. Lightmaps must match exactly.
        boolean scaled = target == depthInput && sourceWidth >= target.bridge.width() && sourceHeight >= target.bridge.height();
        if (!scaled && (sourceWidth != target.bridge.width() || sourceHeight != target.bridge.height())) {
            throw new IllegalArgumentException("Minecraft source size differs from shared input");
        }
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffer);
        glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, 0, 0);
        glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_RECTANGLE, target.texture, 0);
        glDrawBuffer(GL_COLOR_ATTACHMENT0); verifyFramebuffer();
        glViewport(0, 0, target.bridge.width(), target.bridge.height()); glDrawArrays(GL_TRIANGLES, 0, 3);
    }

    public static int[] textureSize(int texture) {
        int binding = glGetInteger(GL_TEXTURE_BINDING_2D);
        try {
            glBindTexture(GL_TEXTURE_2D, texture);
            return new int[]{glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_WIDTH), glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_HEIGHT)};
        } finally { glBindTexture(GL_TEXTURE_2D, binding); }
    }

    public void compositeToTextures(int color, int depth, Matrix4fc inverseVoxy, Matrix4fc vanilla,
                                    float[] fog, float[] fogColor, float[] fade) {
        try (var state = new State()) {
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffer);
            glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, color, 0);
            glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, depth, 0);
            glDrawBuffer(GL_COLOR_ATTACHMENT0);
            int[] output = textureSize(color);
            composite(framebuffer, output[0], output[1], inverseVoxy, vanilla, fog, fogColor, fade);
        }
    }

    /** Output depth is an R32F export of the LOD depth, in Voxy's physical [0,1] range. */
    public void composite(int outputFramebuffer, Matrix4fc inverseVoxy, Matrix4fc vanilla,
                          float[] fog, float[] fogColor, float[] fade) {
        requireFrame();
        composite(outputFramebuffer, colorOutput.bridge.width(), colorOutput.bridge.height(), inverseVoxy, vanilla, fog, fogColor, fade);
    }

    /** Composites over an output of any size: the LOD surfaces are upscaled with NEAREST sampling when smaller. */
    public void composite(int outputFramebuffer, int outputWidth, int outputHeight, Matrix4fc inverseVoxy, Matrix4fc vanilla,
                          float[] fog, float[] fogColor, float[] fade) {
        requireFrame();
        if (fog.length != 4 || fogColor.length != 4 || fade.length != 4) throw new IllegalArgumentException("Expected vec4 composition parameters");
        metalBeforeGl();
        try (var state = new State(); var stack = MemoryStack.stackPush()) {
            rasterState(); glEnable(GL_DEPTH_TEST); glDepthMask(true); glDepthFunc(properties.closerEqualDepthCompare());
            glEnable(GL_BLEND); glBlendEquationSeparate(GL_FUNC_ADD, GL_FUNC_ADD);
            glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, outputFramebuffer); verifyFramebuffer();
            glViewport(0, 0, outputWidth, outputHeight);
            glUseProgram(compositeProgram);
            glActiveTexture(GL_TEXTURE0); glBindTexture(GL_TEXTURE_RECTANGLE, colorOutput.texture); glBindSampler(0, sampler);
            glActiveTexture(GL_TEXTURE1); glBindTexture(GL_TEXTURE_RECTANGLE, depthOutput.texture); glBindSampler(1, sampler);
            glUniform1i(glGetUniformLocation(compositeProgram, "lodColor"), 0);
            glUniform1i(glGetUniformLocation(compositeProgram, "lodDepth"), 1);
            glUniformMatrix4fv(glGetUniformLocation(compositeProgram, "inverseVoxy"), false, inverseVoxy.get(stack.mallocFloat(16)));
            glUniformMatrix4fv(glGetUniformLocation(compositeProgram, "vanilla"), false, vanilla.get(stack.mallocFloat(16)));
            glUniform4fv(glGetUniformLocation(compositeProgram, "fogParameters"), fog);
            glUniform4fv(glGetUniformLocation(compositeProgram, "fogColor"), fogColor);
            glUniform4fv(glGetUniformLocation(compositeProgram, "fadeParameters"), fade);
            glDrawArrays(GL_TRIANGLES, 0, 3);
            // The next Metal frame may overwrite these surfaces only after GL samples them.
            glBeforeMetal();
        }
    }

    /**
     * -Dvoxy.metal.strictInteropSync=true drains the GPU at every GL/Metal handoff (glFinish, Metal waitUntilCompleted),
     * as this bridge did before. By default it uses Apple's interop pattern for shared IOSurfaces: glFlush before
     * Metal uses GL results, and Metal waitUntilScheduled before GL uses Metal results. That keeps the GPU ordering
     * without blocking the CPU until all queued frame work (including Minecraft's own terrain) has finished.
     */
    private static final boolean STRICT_INTEROP_SYNC = Boolean.getBoolean("voxy.metal.strictInteropSync");

    private void metalBeforeGl() {
        if (STRICT_INTEROP_SYNC) backend.finish(); else backend.submitScheduled();
    }

    private static void glBeforeMetal() {
        if (STRICT_INTEROP_SYNC) glFinish(); else glFlush();
    }

    private void rasterState() {
        glBindVertexArray(vao); glDisable(GL_CULL_FACE); glDisable(GL_SCISSOR_TEST); glDisable(GL_STENCIL_TEST);
        glDisable(GL_FRAMEBUFFER_SRGB); glDisable(GL_DITHER); glColorMask(true, true, true, true); glPolygonMode(GL_FRONT_AND_BACK, GL_FILL);
    }

    private void requireFrame() { if (depthInput == null) throw new IllegalStateException("Frame bridge requires resize first"); }
    private static void verifyFramebuffer() {
        int status = glCheckFramebufferStatus(GL_DRAW_FRAMEBUFFER);
        if (status != GL_FRAMEBUFFER_COMPLETE) throw new IllegalStateException("Frame handoff framebuffer status=" + status);
    }

    private final class Surface implements AutoCloseable {
        final IOSurfaceBridge bridge;
        final int texture;
        Surface(int width, int height, IOSurfaceBridge.IOSurfaceFormat format) {
            bridge = IOSurfaceBridge.create(backend.device(), width, height, format); texture = glGenTextures();
            try {
                if (!bridge.bindToGlTexture(texture)) throw new IllegalStateException("CGL frame surface binding failed");
            } catch (RuntimeException | Error failure) { glDeleteTextures(texture); bridge.close(); throw failure; }
        }
        public void close() { glDeleteTextures(texture); bridge.close(); }
    }

    private void releaseSurfaces() {
        if (depthInput != null) depthInput.close(); if (lightInput != null) lightInput.close();
        if (colorOutput != null) colorOutput.close(); if (depthOutput != null) depthOutput.close();
        releaseLightCache();
        depthInput = lightInput = colorOutput = depthOutput = null;
    }

    @Override public void close() {
        if (closed) return;
        backend.finish(); glFinish(); releaseSurfaces();
        glDeleteSamplers(sampler); glDeleteFramebuffers(framebuffer); glDeleteVertexArrays(vao);
        glDeleteProgram(copyProgram); glDeleteProgram(compositeProgram); closed = true;
    }

    private static int shader(int type, String source) {
        int shader = glCreateShader(type); glShaderSource(shader, source); glCompileShader(shader);
        if (glGetShaderi(shader, GL_COMPILE_STATUS) == GL_FALSE) {
            String log = glGetShaderInfoLog(shader); glDeleteShader(shader); throw new IllegalStateException("Frame bridge shader: " + log);
        }
        return shader;
    }
    private static int program(String fragment) {
        int vertex = shader(GL_VERTEX_SHADER, VERTEX), frag = 0, program = 0;
        try {
            frag = shader(GL_FRAGMENT_SHADER, fragment); program = glCreateProgram();
            glAttachShader(program, vertex); glAttachShader(program, frag); glLinkProgram(program);
            if (glGetProgrami(program, GL_LINK_STATUS) == GL_FALSE) throw new IllegalStateException(glGetProgramInfoLog(program));
            return program;
        } catch (RuntimeException | Error failure) { if (program != 0) glDeleteProgram(program); throw failure; }
        finally { glDeleteShader(vertex); if (frag != 0) glDeleteShader(frag); }
    }

    /** Only captures state this bridge changes. Texture state is per-unit; FBO and VAO state stay owned by their objects. */
    private static final class State implements AutoCloseable {
        final int program = glGetInteger(GL_CURRENT_PROGRAM), vao = glGetInteger(GL_VERTEX_ARRAY_BINDING);
        final int draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING), read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
        final int active = glGetInteger(GL_ACTIVE_TEXTURE), depthFunc = glGetInteger(GL_DEPTH_FUNC);
        final int srcRGB = glGetInteger(GL_BLEND_SRC_RGB), dstRGB = glGetInteger(GL_BLEND_DST_RGB);
        final int srcA = glGetInteger(GL_BLEND_SRC_ALPHA), dstA = glGetInteger(GL_BLEND_DST_ALPHA);
        final int eqRGB = glGetInteger(GL_BLEND_EQUATION_RGB), eqA = glGetInteger(GL_BLEND_EQUATION_ALPHA);
        final boolean depthWrite = glGetBoolean(GL_DEPTH_WRITEMASK);
        final int[] viewport = new int[4], textures = new int[2], rectangles = new int[2], samplers = new int[2];
        final boolean[] masks = new boolean[4];
        final int[] enables = {GL_DEPTH_TEST, GL_BLEND, GL_CULL_FACE, GL_SCISSOR_TEST, GL_STENCIL_TEST, GL_FRAMEBUFFER_SRGB, GL_DITHER};
        final boolean[] enabled = new boolean[enables.length];
        final int polygon;
        State() {
            glGetIntegerv(GL_VIEWPORT, viewport);
            try (var stack = MemoryStack.stackPush()) {
                var values = stack.malloc(4); glGetBooleanv(GL_COLOR_WRITEMASK, values);
                for (int i = 0; i < 4; i++) masks[i] = values.get(i) != 0;
                var modes = stack.mallocInt(2); glGetIntegerv(GL_POLYGON_MODE, modes); polygon = modes.get(0);
            }
            for (int i = 0; i < enables.length; i++) enabled[i] = glIsEnabled(enables[i]);
            for (int i = 0; i < 2; i++) {
                glActiveTexture(GL_TEXTURE0 + i); textures[i] = glGetInteger(GL_TEXTURE_BINDING_2D);
                rectangles[i] = glGetInteger(GL_TEXTURE_BINDING_RECTANGLE); samplers[i] = glGetInteger(GL_SAMPLER_BINDING);
            }
            glActiveTexture(active);
        }
        public void close() {
            for (int i = 0; i < 2; i++) {
                glActiveTexture(GL_TEXTURE0 + i); glBindTexture(GL_TEXTURE_2D, textures[i]);
                glBindTexture(GL_TEXTURE_RECTANGLE, rectangles[i]); glBindSampler(i, samplers[i]);
            }
            glActiveTexture(active); glUseProgram(program); glBindVertexArray(vao);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw); glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
            glViewport(viewport[0], viewport[1], viewport[2], viewport[3]);
            glColorMask(masks[0], masks[1], masks[2], masks[3]); glDepthMask(depthWrite); glDepthFunc(depthFunc);
            glBlendFuncSeparate(srcRGB, dstRGB, srcA, dstA); glBlendEquationSeparate(eqRGB, eqA);
            glPolygonMode(GL_FRONT_AND_BACK, polygon);
            for (int i = 0; i < enables.length; i++) { if (enabled[i]) glEnable(enables[i]); else glDisable(enables[i]); }
        }
    }
}
