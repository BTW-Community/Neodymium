package makamys.neodymium.mixin.renderdistance;

import makamys.neodymium.util.IntegratedViewDistance;
import net.minecraft.src.Entity;
import net.minecraft.src.MathHelper;
import net.minecraft.src.World;
import net.minecraft.src.WorldServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

// Entities in chunks loaded only for the extended view distance don't count towards the caps.
@Mixin(World.class)
public abstract class WorldViewDistanceMixin {
    @Redirect(method = "countEntitiesThatApplyToSpawnCap", at = @At(value = "INVOKE", target = "Lnet/minecraft/src/Entity;doesEntityApplyToSpawnCap()Z"))
    private boolean nd$spawnCap(Entity entity) {
        return entity.doesEntityApplyToSpawnCap() && !nd$inExtension(entity);
    }

    @Redirect(method = "getNumEntitiesThatApplyToSquidPossessionCap", at = @At(value = "INVOKE", target = "Lnet/minecraft/src/Entity;doesEntityApplyToSquidPossessionCap()Z"))
    private boolean nd$squidCap(Entity entity) {
        return entity.doesEntityApplyToSquidPossessionCap() && !nd$inExtension(entity);
    }

    @Unique
    private boolean nd$inExtension(Entity entity) {
        return (Object) this instanceof WorldServer world && IntegratedViewDistance.isExtension(world,
                MathHelper.floor_double(entity.posX / 16.0), MathHelper.floor_double(entity.posZ / 16.0));
    }
}
