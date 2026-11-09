package makamys.neodymium.mixin;

import net.minecraft.src.GuiButton;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(GuiButton.class)
public interface GuiButtonAccessor {
    @Accessor("width")
    int nd$getWidth();

    @Accessor("height")
    int nd$getHeight();
}
