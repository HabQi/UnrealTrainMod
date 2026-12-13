/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.mixin;

import com.unrealtrainmod.client.RenderDiagnostics;
import com.unrealtrainmod.client.compat.iris.IrisModelRenderer;
import com.unrealtrainmod.client.compat.iris.IrisTranslucentQueue;
import com.unrealtrainmod.client.texture.MaterialTexture;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "net.irisshaders.iris.pipeline.IrisRenderingPipeline", remap = false)
public abstract class IrisPipelineMixin {
    @Inject(method = "beginTranslucents", at = @At("RETURN"))
    private void unrealtrainmod$drawVehicleTransparency(CallbackInfo callback) {
        RenderDiagnostics.mark("translucentAndLights");
        IrisTranslucentQueue.draw();
        RenderDiagnostics.mark("flares");
        com.unrealtrainmod.client.renderer.VehicleFlareRenderer.draw(null);
        RenderDiagnostics.mark("afterTranslucents");
    }

    @Inject(method = "destroy", at = @At("HEAD"))
    private void unrealtrainmod$releaseResources(CallbackInfo callback) {
        RenderDiagnostics.mark("pipelineDestroy");
        com.unrealtrainmod.client.track.ClientTrackCache.INSTANCE.invalidateGpuBuffers();
        IrisModelRenderer.clear();
        MaterialTexture.invalidatePbr();
    }
}
