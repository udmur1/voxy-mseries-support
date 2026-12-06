package me.cortex.voxy.tools;

import me.cortex.voxy.common.Logger;

/**
 * Development-only CPU wall-clock timing of the Metal LOD path (-Dvoxy.dev.world). Wall time includes the GPU waits
 * that backend.finish()/glFinish() impose, which is what limits frame rate. Render thread only.
 */
public final class MetalDevTiming {
    private MetalDevTiming() {}

    public static final boolean ENABLED = Boolean.getBoolean("voxy.dev.world");
    /** -Dvoxy.dev.syncTiming: wait for the GPU after every stage, so each stage is charged its own GPU work. */
    public static final boolean SYNC = ENABLED && Boolean.getBoolean("voxy.dev.syncTiming");
    private static Runnable sync = () -> {};
    /** Commits the Metal work encoded so far without waiting, so each stage's GPU time is charged to it. */
    private static Runnable split = () -> {};
    public static void setSplit(Runnable commit) { split = commit; }

    public static void setSync(Runnable gpuSync) { sync = gpuSync; }

    public enum Stage { BOUNDS, COPY_INPUTS, OPAQUE, HIZ, PRIMARY_WORK, BUILD, TEMPORAL, SSAO, TRANSLUCENT, EXPORT, COMPOSITE, FACE_TAIL, RING, MODELS }

    private static final long[] stageNanos = new long[Stage.values().length];
    private static long viewportNanos, viewports, frames, lastFrameMark = -1;
    private static long stageStart;
    private static long waitFirstNanos, waitLaterNanos, gpuNanos, gpuBuffers;

    private static final long[] stageGpuNanos = new long[Stage.values().length + 1];
    private static final it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap bufferStage = new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();
    /** Ordinal of the stage now running; Stage.values().length outside a Voxy viewport. */
    private static int runningStage = Stage.values().length;

    /** A Metal command buffer was committed while the running stage was encoding. */
    public static void committed(long buffer) { bufferStage.put(buffer, runningStage); }

    /** GPU execution time of one retired Metal command buffer, charged to the stage that committed it. */
    public static void gpu(long buffer, long nanos) {
        gpuNanos += nanos; gpuBuffers++;
        int stage = bufferStage.containsKey(buffer) ? bufferStage.remove(buffer) : Stage.values().length;
        stageGpuNanos[stage] += nanos;
    }

    /** Time the CPU spent in the build's GPU wait, split by first and later (Cubism) faces. */
    public static void buildWait(long nanos, boolean laterFace) {
        if (!ENABLED) return;
        if (laterFace) waitLaterNanos += nanos; else waitFirstNanos += nanos;
    }

    public static void begin() { if (ENABLED) { stageStart = System.nanoTime(); runningStage = 0; } }

    /** Ends the running stage and starts the next. */
    public static void stage(Stage stage) {
        if (!ENABLED) return;
        if (SYNC) { sync.run(); org.lwjgl.opengl.GL11.glFinish(); } else split.run();
        long now = System.nanoTime();
        stageNanos[stage.ordinal()] += now - stageStart;
        stageStart = now;
        runningStage = stage.ordinal() + 1;
    }

    /** One Voxy draw of one viewport (one cube face with Cubism). */
    public static void viewport(long nanos, long clientFrame) {
        if (!ENABLED) return;
        viewportNanos += nanos; viewports++;
        if (clientFrame != lastFrameMark) { frames++; lastFrameMark = clientFrame; }
    }

    /** Logs and resets the averages since the last report. */
    public static void report(String label, int fps) {
        if (!ENABLED || frames == 0) { Logger.info("Metal timing [" + label + "] fps=" + fps + " (no Voxy frames)"); return; }
        var out = new StringBuilder("Metal timing [").append(label).append("] fps=").append(fps)
                .append(String.format(" voxy=%.2fms/frame viewports/frame=%.2f per-viewport=%.2fms |",
                        viewportNanos / 1e6 / frames, viewports / (double) frames, viewportNanos / 1e6 / viewports));
        for (var stage : Stage.values()) out.append(String.format(" %s=%.2f", stage.name().toLowerCase(), stageNanos[stage.ordinal()] / 1e6 / frames));
        out.append(String.format(" | buildWait first=%.2f later=%.2f | metalGpu=%.2f buffers=%.1f", waitFirstNanos / 1e6 / frames,
                waitLaterNanos / 1e6 / frames, gpuNanos / 1e6 / frames, gpuBuffers / (double) frames));
        out.append(" | gpu:");
        for (var stage : Stage.values()) if (stageGpuNanos[stage.ordinal()] > 0) out.append(String.format(" %s=%.2f", stage.name().toLowerCase(), stageGpuNanos[stage.ordinal()] / 1e6 / frames));
        out.append(String.format(" other=%.2f", stageGpuNanos[Stage.values().length] / 1e6 / frames));
        Logger.info(out.append(" (ms/frame)").toString());
        java.util.Arrays.fill(stageGpuNanos, 0);
        waitFirstNanos = waitLaterNanos = gpuNanos = gpuBuffers = 0;
        java.util.Arrays.fill(stageNanos, 0); viewportNanos = viewports = frames = 0;
    }
}
