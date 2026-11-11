package makamys.neodymium.mixin;

import net.minecraft.src.ClippingHelper;
import net.minecraft.src.Frustrum;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(Frustrum.class)
public interface FrustrumAccessor {
    @Accessor("clippingHelper")
    ClippingHelper nd$getClippingHelper();

    @Accessor("xPosition")
    double nd$getX();

    @Accessor("yPosition")
    double nd$getY();

    @Accessor("zPosition")
    double nd$getZ();
}
