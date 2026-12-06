package me.cortex.voxy.client.mixin.minecraft.world;

import me.cortex.voxy.client.config.VoxyConfig;
import net.minecraft.client.gui.screens.worldselection.WorldOpenFlows;
import net.minecraft.world.level.storage.LevelStorageSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Worlds with custom world generation (Cubism planets) are "experimental", and vanilla asks for a backup each time one
 * opens. With skipExperimentalWorldWarning (on by default) the world opens as if "I Know What I'm Doing!" was pressed.
 * Pre-1.16 customized worlds still get the prompt.
 */
@Mixin(WorldOpenFlows.class)
public class MixinWorldOpenFlows {
    @Inject(method = "askForBackup", at = @At("HEAD"), cancellable = true, require = 0)
    private void voxy$skipExperimentalWarning(LevelStorageSource.LevelStorageAccess access, boolean customized,
                                              Runnable onProceed, Runnable onCancel, CallbackInfo ci) {
        if (customized || !VoxyConfig.CONFIG.skipExperimentalWorldWarning) return;
        ci.cancel();
        onProceed.run();
    }
}
