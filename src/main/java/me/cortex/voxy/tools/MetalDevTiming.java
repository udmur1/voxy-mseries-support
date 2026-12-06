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

    public static void setSync(Runnable gpuSync) { sync = gpuSync; }

    public enum Stage { BOUNDS, COPY_INPUTS, OPAQUE, HIZ, PRIMARY_WORK, BUILD, TEMPORAL, SSAO, TRANSLUCENT, EXPORT, COMPOSITE, RING_MODELS }

    private static final long[] stageNanos = new long[Stage.values().length];
    private static long viewportNanos, viewports, frames, lastFrameMark = -1;
    private static long stageStart;

    public static void begin() { if (ENABLED) stageStart = System.nanoTime(); }

    /** Ends the running stage and starts the next. */
    public static void stage(Stage stage) {
        if (!ENABLED) return;
        if (SYNC) { sync.run(); org.lwjgl.opengl.GL11.glFinish(); }
        long now = System.nanoTime();
        stageNanos[stage.ordinal()] += now - stageStart;
        stageStart = now;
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
        Logger.info(out.append(" (ms/frame)").toString());
        java.util.Arrays.fill(stageNanos, 0); viewportNanos = viewports = frames = 0;
    }
}
