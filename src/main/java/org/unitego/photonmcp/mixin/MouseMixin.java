package org.unitego.photonmcp.mixin;

import net.minecraft.client.MouseHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.unitego.photonmcp.PhotonMcp;

@Mixin(MouseHandler.class)
public class MouseMixin {
    @Inject(method = {"grabMouse", "releaseMouse"}, at = @At("HEAD"), cancellable = true)
    private void photonMcp$keepCursor(CallbackInfo callback) {
        if (PhotonMcp.inCommand()) callback.cancel();
    }
}
