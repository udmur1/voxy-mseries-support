package me.cortex.voxy.client.config;

/**
 * Resolution the Metal renderer draws LODs at, relative to the screen. The LOD image is scaled up when it is
 * composited into Minecraft's frame; Minecraft's own terrain keeps full resolution.
 */
public enum LodResolution {
    FULL(1.0f),
    THREE_QUARTERS(0.75f),
    HALF(0.5f),
    QUARTER(0.25f);

    public final float scale;

    LodResolution(float scale) {
        this.scale = scale;
    }
}
