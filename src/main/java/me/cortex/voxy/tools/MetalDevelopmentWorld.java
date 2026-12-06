package me.cortex.voxy.tools;

import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.common.Logger;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.world.level.*;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;

/** Explicit opt-in real-world acceptance run; never accesses a launcher instance. */
public final class MetalDevelopmentWorld {
    private static boolean started;
    private static int ticks, worldTicks, reloadTicks;
    private static String worldName;
    private static boolean reloadPending;
    private static boolean preparationReopened;
    private static int readyTicks;
    private static boolean preparationInterrupted;
    private MetalDevelopmentWorld() {}

    /** -Dvoxy.dev.worldPreset=namespace:id creates the acceptance world from a data-pack world preset (e.g. cubism:cube). */
    private static java.util.function.Function<net.minecraft.core.HolderLookup.Provider, net.minecraft.world.level.levelgen.WorldDimensions> developmentDimensions() {
        String preset = System.getProperty("voxy.dev.worldPreset");
        if (preset == null || preset.isBlank()) return WorldPresets::createNormalWorldDimensions;
        var key = net.minecraft.resources.ResourceKey.create(net.minecraft.core.registries.Registries.WORLD_PRESET,
                net.minecraft.resources.Identifier.parse(preset));
        Logger.info("Metal acceptance world uses world preset " + preset);
        return registries -> registries.lookupOrThrow(net.minecraft.core.registries.Registries.WORLD_PRESET).getOrThrow(key).value().createWorldDimensions();
    }

    public static void tick(Minecraft client) {
        if (!Boolean.getBoolean("voxy.dev.world")) return;
        acceptConfirmScreens(client);
        if (!FabricLoader.getInstance().isDevelopmentEnvironment()
                || !client.gameDirectory.toPath().toAbsolutePath().normalize().getFileName().toString().equals("run-metal-263")) {
            throw new IllegalStateException("The Metal development world requires Loom's isolated run-metal-263 directory");
        }
        if (!started) {
            if (++ticks < 60 || client.gui.overlay() != null) return;
            started = true;
            client.options.pauseOnLostFocus = false;
            client.options.renderDistance().set(3);
            VoxyConfig.CONFIG.sectionRenderDistance = 2;
            VoxyConfig.CONFIG.serviceThreads = 2;
            if (Boolean.getBoolean("voxy.dev.lodBenchmark") || System.getProperty("voxy.dev.lodChunks") != null) {
                client.options.renderDistance().set(2);
                VoxyConfig.CONFIG.setFogMode(me.cortex.voxy.client.core.NormalRenderPipeline.FogMode.FADE);
                VoxyConfig.CONFIG.setSSAOMode(me.cortex.voxy.client.core.SSAO.SSAOMode.BASIC);
                int chunks = Integer.getInteger("voxy.dev.lodChunks", 64);
                if (chunks < 20 || chunks > 128) throw new IllegalArgumentException("Development LOD radius outside 20..128 chunks");
                VoxyConfig.CONFIG.sectionRenderDistance = chunks / 32f;
            }
            // Reproduce a player's settings: -Dvoxy.dev.renderDistance, lodDistance, serviceThreads, fullscreen, disableLod.
            if (Integer.getInteger("voxy.dev.renderDistance") != null) client.options.renderDistance().set(Integer.getInteger("voxy.dev.renderDistance"));
            if (System.getProperty("voxy.dev.lodDistance") != null) VoxyConfig.CONFIG.sectionRenderDistance = Float.parseFloat(System.getProperty("voxy.dev.lodDistance"));
            if (Integer.getInteger("voxy.dev.serviceThreads") != null) VoxyConfig.CONFIG.serviceThreads = Integer.getInteger("voxy.dev.serviceThreads");
            if (Boolean.getBoolean("voxy.dev.disableLod")) VoxyConfig.CONFIG.enableRendering = false;
            if (Boolean.getBoolean("voxy.dev.fullscreen")) client.getWindow().setWindowed(1728, 1084);// 3456x2168 pixels on a 2x Retina display
            String existing = System.getProperty("voxy.dev.existingWorld");
            if (existing != null) {
                if (existing.isBlank() || !java.nio.file.Path.of(existing).getFileName().toString().equals(existing)
                        || existing.equals(".") || existing.equals("..")) throw new IllegalArgumentException("Expected a development save folder name");
                worldName = existing;
                Logger.info("Opening isolated copied Metal acceptance world " + worldName);
                client.createWorldOpenFlows().openWorld(worldName, () -> {});
                return;
            }
            String name = worldName = "Metal-acceptance-" + System.currentTimeMillis();
            Logger.info("Creating new Metal acceptance world " + name);
            client.createWorldOpenFlows().createFreshLevel(name,
                    new LevelSettings(name, GameType.CREATIVE, LevelSettings.DifficultySettings.DEFAULT, true, WorldDataConfiguration.DEFAULT),
                    new WorldOptions(263L, false, false), developmentDimensions(), client.gui.screen());
            return;
        }
        if (reloadPending && client.level == null) {
            if (++reloadTicks == 60) {
                reloadPending = false; reloadTicks = 0;
                Logger.info("Reopening the same Metal acceptance world " + worldName);
                client.createWorldOpenFlows().openWorld(worldName, () -> {});
            }
            return;
        }
        if (client.level == null || client.player == null || client.getConnection() == null || client.gui.overlay() != null) return;
        worldTicks++;
        if (System.getProperty("voxy.dev.existingWorld") != null && System.getProperty("voxy.dev.cameraPath") == null) {
            if (Boolean.getBoolean("voxy.dev.lodBenchmark")) {
                MetalLodBenchmark.tick(client, worldTicks);
                return;
            }
            if (worldTicks == 20) {
                client.getConnection().sendCommand("gamemode spectator");
                client.getConnection().sendCommand("tp @s -379 150 182 0 20");
                client.getConnection().sendCommand("time set noon");
                client.getConnection().sendCommand("gamerule advance_time false");
            }
            if (Boolean.getBoolean("voxy.dev.cameraSweep")) {
                if (worldTicks == 240) client.getConnection().sendCommand("tp @s -443 150 182 90 20");
                if (worldTicks == 480) client.getConnection().sendCommand("tp @s -443 150 246 180 20");
                if (worldTicks == 720) client.getConnection().sendCommand("tp @s -379 150 182 0 20");
            }
            if (worldTicks % 120 == 0) Screenshot.grab(client, false);
            if (worldTicks == 1000) { Logger.info("Copied-world Metal stability capture complete"); client.stop(); }
            return;
        }
        if (Boolean.getBoolean("voxy.dev.preparation")) {
            if (worldTicks == 20) { client.getConnection().sendCommand("gamemode spectator"); command(client, 0); }
            if (worldTicks == 60) me.cortex.voxy.client.LodPreparation.arm(client, 8);
            if (worldTicks == 85 && !me.cortex.voxy.client.LodPreparation.ready(client)) {
                preparationInterrupted = true; reloadPending = true; client.disconnectWithSavingScreen();
                Logger.info("Preparation test interrupting unfinished work for restart"); return;
            }
            if (worldTicks > 60 && me.cortex.voxy.client.LodPreparation.ready(client)) {
                if (++readyTicks == 80) {
                    if (!preparationReopened) {
                        Screenshot.grab(client, false); preparationReopened = true; reloadPending = true;
                        client.disconnectWithSavingScreen(); Logger.info("Preparation test reopening READY world"); readyTicks = 0;
                    } else { Logger.info("Preparation test PASS: READY persisted and no repeated generation; interrupted=" + preparationInterrupted); client.stop(); }
                }
            }
            if (worldTicks > 1800) throw new IllegalStateException("Preparation test timed out");
            return;
        }
        if (System.getProperty("voxy.dev.cameraPath") != null && (worldTicks == 300 || worldTicks == 600 || worldTicks == 900 || worldTicks == 1200)) {
            Screenshot.grab(client, false);
        }
        // Average over the second half of each camera stop, after loading settles.
        if (worldTicks % 300 == 170) MetalDevTiming.report("warmup", client.getFps());
        if (worldTicks % 300 == 290) MetalDevTiming.report("stop " + (worldTicks / 300), client.getFps());
        switch (worldTicks) {
            case 20 -> { client.getConnection().sendCommand("gamemode spectator"); command(client, 0); }
            case 320 -> command(client, 128);
            case 620 -> command(client, 256);
            case 920 -> command(client, 384);
            case 1220 -> command(client, 0);
            case 1400 -> { Screenshot.grab(client, false); VoxyConfig.CONFIG.enableRendering = false; client.levelExtractor.allChanged(); Logger.info("Metal acceptance LOD disabled for comparison"); }
            case 1420 -> { Screenshot.grab(client, false); VoxyConfig.CONFIG.enableRendering = true; client.levelExtractor.allChanged(); Logger.info("Metal acceptance LOD enabled"); }
            case 1520 -> { Screenshot.grab(client, false); if (!Boolean.getBoolean("voxy.dev.fullscreen")) client.getWindow().setWindowed(960, 600); Logger.info("Metal acceptance resize"); }
            case 1720 -> { Screenshot.grab(client, false); Logger.info("Metal acceptance capture complete"); }
            case 1800 -> { reloadPending = true; client.disconnectWithSavingScreen(); Logger.info("Metal acceptance world disconnected for reload"); }
            case 2100 -> { Screenshot.grab(client, false); Logger.info("Metal acceptance reload capture complete"); }
            case 2140 -> client.stop();
        }
    }

    private static Object lastConfirmed;

    /**
     * Unattended runs must not stop on a yes/no screen, such as the experimental-settings warning that worlds with
     * custom world generation (e.g. Cubism planets) show on load. Any screen holding a boolean callback is accepted.
     */
    private static void acceptConfirmScreens(Minecraft client) {
        Object screen = client.gui.screen();
        if (screen == null || screen == lastConfirmed) return;
        for (Class<?> type = screen.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            for (var field : type.getDeclaredFields()) {
                if (!it.unimi.dsi.fastutil.booleans.BooleanConsumer.class.isAssignableFrom(field.getType())) continue;
                try {
                    field.setAccessible(true);
                    var callback = (it.unimi.dsi.fastutil.booleans.BooleanConsumer) field.get(screen);
                    if (callback == null) continue;
                    lastConfirmed = screen;
                    Logger.info("Metal acceptance auto-confirmed " + screen.getClass().getName());
                    callback.accept(true);
                    return;
                } catch (ReflectiveOperationException | RuntimeException ignored) {}
            }
        }
    }

    private static int cameraStep;

    /**
     * -Dvoxy.dev.cameraPath="cmd|cmd|..." replaces the default camera stops with these commands (one per stop,
     * repeating), and screenshots shortly before each next stop. Relative teleports suit worlds whose spawn is not
     * near the origin, such as Cubism's cube planets.
     */
    private static void command(Minecraft client, int z) {
        String path = System.getProperty("voxy.dev.cameraPath");
        if (path != null && !path.isBlank()) {
            String[] stops = path.split("\\|");
            String stop = stops[cameraStep++ % stops.length].trim();
            client.getConnection().sendCommand(stop.startsWith("/") ? stop.substring(1) : stop);
            Logger.info("Metal acceptance camera command: " + stop);
            return;
        }
        client.getConnection().sendCommand("tp @s 0 150 " + z + " 0 30");
        Logger.info("Metal acceptance camera at z=" + z);
    }
}
