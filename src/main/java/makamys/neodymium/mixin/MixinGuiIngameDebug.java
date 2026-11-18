package makamys.neodymium.mixin;

import api.client.debug.DebugInfoSection;
import api.client.debug.DebugRegistry;
import api.client.debug.DebugRegistryUtils;
import net.minecraft.src.FontRenderer;
import net.minecraft.src.GuiIngame;
import net.minecraft.src.Minecraft;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.List;

/** The plain F3 page shows only its first line (version, fps, chunk updates); alt's graphs and shift's pie chart stay. */
@Mixin(GuiIngame.class)
public abstract class MixinGuiIngameDebug {
    @Shadow @Final private Minecraft mc;

    @Redirect(method = "renderDebugOverlay", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/src/GuiIngame;renderDebugPage(Lnet/minecraft/src/FontRenderer;Lapi/client/debug/DebugRegistryUtils$Side;II)V"))
    private void nd$firstLineOnly(GuiIngame self, FontRenderer font, DebugRegistryUtils.Side side, int width, int height) {
        if (side != DebugRegistryUtils.Side.LEFT)
            return;
        DebugInfoSection section = DebugRegistryUtils.getSectionWithID(DebugRegistry.mcSectionID);
        if (section == null)
            return;
        List<String> lines = section.getLines(mc, mc.gameSettings.extendedDebugInfo);
        if (!lines.isEmpty())
            font.drawStringWithShadow(lines.get(0), 2, 2, 0xFFFFFF); // where and how the page draws it
    }
}
