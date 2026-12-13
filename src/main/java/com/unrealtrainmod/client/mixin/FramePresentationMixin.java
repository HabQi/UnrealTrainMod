/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.mixin;

import com.unrealtrainmod.client.RenderDiagnostics;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Both calls occur after RenderFrameEvent.Post. Observe the caller so Sodium can replace the blit. */
@Mixin(Minecraft.class)
public abstract class FramePresentationMixin {
    @Inject(method = "runTick(Z)V", at = @At(value = "INVOKE",
            target = "Lcom/mojang/blaze3d/pipeline/RenderTarget;blitToScreen(II)V"), require = 0)
    private void unrealtrainmod$beforeBlit(boolean renderLevel, CallbackInfo ci) {
        RenderDiagnostics.mark("blitToScreen");
    }

    @Inject(method = "runTick(Z)V", at = @At(value = "INVOKE",
            target = "Lcom/mojang/blaze3d/pipeline/RenderTarget;blitToScreen(II)V", shift = At.Shift.AFTER), require = 0)
    private void unrealtrainmod$afterBlit(boolean renderLevel, CallbackInfo ci) {
        RenderDiagnostics.afterBlit();
    }

    @Inject(method = "runTick(Z)V", at = @At(value = "INVOKE",
            target = "Lcom/mojang/blaze3d/platform/Window;updateDisplay()V"), require = 0)
    private void unrealtrainmod$beforeDisplay(boolean renderLevel, CallbackInfo ci) {
        RenderDiagnostics.mark("updateDisplay");
    }

    @Inject(method = "runTick(Z)V", at = @At(value = "INVOKE",
            target = "Lcom/mojang/blaze3d/platform/Window;updateDisplay()V", shift = At.Shift.AFTER), require = 0)
    private void unrealtrainmod$afterDisplay(boolean renderLevel, CallbackInfo ci) {
        RenderDiagnostics.presented();
    }
}
