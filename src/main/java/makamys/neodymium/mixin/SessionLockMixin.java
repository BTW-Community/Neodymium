package makamys.neodymium.mixin;

import net.minecraft.src.SaveHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Vanilla checks session.lock for every saved chunk (slow on Windows): check at most once per second. */
@Mixin(SaveHandler.class)
public class SessionLockMixin {
    @Unique
    private long nd$lastSessionCheckMs;

    @Inject(method = "checkSessionLock", at = @At("HEAD"), cancellable = true)
    private void nd$throttleSessionLockCheck(CallbackInfo ci) {
        long now = System.currentTimeMillis();
        if (now - nd$lastSessionCheckMs < 1000) {
            ci.cancel();
            return;
        }
        nd$lastSessionCheckMs = now;
    }
}
