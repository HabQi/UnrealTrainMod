/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.mixin;

import com.unrealtrainmod.client.RenderDiagnostics;
import com.unrealtrainmod.client.compat.iris.IrisCompat;
import com.unrealtrainmod.client.compat.iris.IrisShadowStats;
import com.unrealtrainmod.client.compat.iris.IrisVehicleInstances;
import com.unrealtrainmod.client.renderer.instancing.VehiclePartCulling;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "net.irisshaders.iris.shadows.ShadowRenderer", remap = false)
public abstract class IrisShadowRendererMixin {
    @Inject(method = "renderEntities", at = @At("HEAD"))
    private void unrealtrainmod$beginVehicles(CallbackInfoReturnable<Integer> ci) {
        VehiclePartCulling.beginView(true);
        IrisVehicleInstances.beginEntities(true);
    }

    @Inject(method = "renderEntities", at = @At("RETURN"))
    private void unrealtrainmod$endVehicles(CallbackInfoReturnable<Integer> ci) {
        try { IrisVehicleInstances.endEntities(true); }
        finally { VehiclePartCulling.endView(); }
    }

    @Inject(method = "renderShadows", at = @At("HEAD"))
    private void unrealtrainmod$beginShadowPass(CallbackInfo callback) {
        RenderDiagnostics.mark("shadowBegin");
        IrisShadowStats.beginPass();
    }

    @Inject(method = "renderShadows", at = @At("RETURN"))
    private void unrealtrainmod$endShadowPass(CallbackInfo callback) {
        IrisShadowStats.endPass();
        RenderDiagnostics.mark("shadowEnd");
    }

    @Inject(method = "renderShadows", at = @At(value = "INVOKE", target =
            "Lnet/irisshaders/iris/shadows/ShadowRenderer;copyPreTranslucentDepth(Lnet/irisshaders/iris/mixin/LevelRendererAccessor;)V"))
    private void unrealtrainmod$trackShadows(CallbackInfo callback) {
        IrisCompat.renderTrackShadows();
        RenderDiagnostics.mark("shadowDepthCopy");
    }
}
