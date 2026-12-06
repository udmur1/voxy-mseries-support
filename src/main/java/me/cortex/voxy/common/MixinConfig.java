package me.cortex.voxy.common;

import net.fabricmc.loader.api.FabricLoader;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;

import java.util.Set;

public class MixinConfig implements IMixinConfigPlugin {
    private String mixinPackage;
    private final Set<String> fallThrough;

    public MixinConfig() {
        this.fallThrough = Set.of();
    }

    private static Boolean irisLegacyApi;

    /**
     * True when Iris is installed and older than 1.12. Voxy's shader-pack integration is written against Iris 1.11;
     * with Iris 1.12 or newer it stays off (its mixins are not applied and the plain pipeline is used).
     */
    public static boolean irisLegacyApi() {
        if (irisLegacyApi == null) {
            irisLegacyApi = FabricLoader.getInstance().getModContainer("iris").map(iris -> {
                try {
                    return iris.getMetadata().getVersion().compareTo(net.fabricmc.loader.api.SemanticVersion.parse("1.12.0-")) < 0;
                } catch (net.fabricmc.loader.api.VersionParsingException e) {
                    throw new IllegalStateException(e);
                }
            }).orElse(false);
        }
        return irisLegacyApi;
    }

    @Override
    public void onLoad(String mixinPackage) {
        this.mixinPackage = mixinPackage + ".";//we want to get rid of the .
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixin) {
        if (mixin.startsWith(this.mixinPackage)) {
            var pth = mixin.substring(this.mixinPackage.length());
            if (!pth.contains(".")) return true;
            var targetMod = pth.substring(0, pth.indexOf('.'));
            //filter out fallthrough and if the mod is actually loaded
            if (this.fallThrough.contains(targetMod)) return true;
            // The Iris mixins target Iris 1.11's per-location uniform and pipeline API, which Iris 1.12 replaced.
            if (targetMod.equals("iris")) return irisLegacyApi();
            if (FabricLoader.getInstance().isModLoaded(targetMod)) return true;
            //need to remove it cause it shouldnt be applied
            return false;
        }
        return true;
    }
}
