/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.mixin;

import com.unrealtrainmod.client.ClientConfig;
import com.unrealtrainmod.client.compat.iris.IrisCompat;
import com.unrealtrainmod.client.renderer.hiz.VehicleHiZPotential;

import com.unrealtrainmod.client.compat.iris.IrisVehicleInstances;
import com.unrealtrainmod.client.renderer.instancing.VehiclePartCulling;
import net.minecraft.client.renderer.LevelRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LevelRenderer.class)
public abstract class VehicleEntityPassMixin {
    @Inject(method = "renderLevel", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/client/multiplayer/ClientLevel;entitiesForRendering()Ljava/lang/Iterable;"))
    private void unrealtrainmod$beginVehicles(CallbackInfo ci) {
        VehiclePartCulling.beginView(false);
        if (IrisCompat.active()) IrisVehicleInstances.beginEntities(false);
        else VehicleHiZPotential.beginView(false, ClientConfig.LOG_VEHICLE_INSTANCING_STATS.getAsBoolean());
    }

    @Inject(method = "renderLevel", at = @At(value = "INVOKE", ordinal = 0, target =
            "Lnet/minecraft/client/renderer/MultiBufferSource$BufferSource;endLastBatch()V"))
    private void unrealtrainmod$endVehicles(CallbackInfo ci) {
        try { IrisVehicleInstances.endEntities(false); }
        finally { VehiclePartCulling.endView(); }
    }
}
