/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.mixin;

import com.unrealtrainmod.client.RenderDiagnostics;
import com.unrealtrainmod.client.compat.iris.IrisCompat;
import com.unrealtrainmod.client.compat.iris.IrisBatchProgram;
import com.unrealtrainmod.client.compat.iris.IrisTranslucentQueue;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "net.irisshaders.iris.pipeline.IrisRenderingPipeline", remap = false)
public abstract class IrisPipelineMixin {
    @Inject(method = "beginTranslucents", at = @At("HEAD"))
    private void unrealtrainmod$beforeDeferred(CallbackInfo callback) {
        if (!IrisTranslucentQueue.separateEntityDraws()) unrealtrainmod$drawVehicleTransparency();
    }

    @Inject(method = "beginTranslucents", at = @At("RETURN"))
    private void unrealtrainmod$afterDeferred(CallbackInfo callback) {
        if (IrisTranslucentQueue.separateEntityDraws()) unrealtrainmod$drawVehicleTransparency();
    }

    @Unique
    private static void unrealtrainmod$drawVehicleTransparency() {
        RenderDiagnostics.mark("translucentAndLights");
        IrisTranslucentQueue.draw();
        RenderDiagnostics.mark("flares");
        com.unrealtrainmod.client.renderer.VehicleFlareRenderer.draw(null);
        RenderDiagnostics.mark("afterTranslucents");
    }

    @Inject(method = "destroy", at = @At("HEAD"))
    private void unrealtrainmod$releaseResources(CallbackInfo callback) {
        if (IrisBatchProgram.ENABLED) IrisBatchProgram.release(this);
        IrisCompat.onPipelineDestroy();
    }
}
