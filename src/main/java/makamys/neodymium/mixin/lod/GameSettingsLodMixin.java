package makamys.neodymium.mixin.lod;

import net.minecraft.src.GameSettings;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * The old render distance experiment allowed values 4 and 5 ("ultrafar", "veryfar"), which break vanilla's
 * renderer now that far terrain is handled by LOD rendering. Clamp them back to "far".
 */
@Mixin(GameSettings.class)
public class GameSettingsLodMixin {
    @Shadow public int renderDistance;

    @Inject(method = "loadOptions", at = @At("RETURN"))
    private void nd$clampRenderDistance(CallbackInfo ci) {
        if (renderDistance < 0 || renderDistance > 3)
            renderDistance = 0;
    }
}
