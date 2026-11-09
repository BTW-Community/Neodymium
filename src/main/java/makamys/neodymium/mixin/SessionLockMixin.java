package makamys.neodymium.mixin;

import net.minecraft.src.SaveHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Vanilla checks the world's session lock (opens and reads {@code session.lock}) for every single chunk it
 * saves. An autosave saves hundreds of chunks, and opening files is slow on Windows (more so with a virus
 * scanner), which made autosave ticks take hundreds of ms. Check at most once per second instead: another
 * game taking over the world is still noticed, just up to a second later.
 */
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
