/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.unrealtrainmod.client.compat.iris.IrisVehicleInstances;
import com.unrealtrainmod.client.renderer.instancing.VehiclePartCulling;
import com.unrealtrainmod.client.renderer.instancing.VehicleQueuePotential;
import com.unrealtrainmod.entity.TrainEntity;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(EntityRenderDispatcher.class)
public abstract class VehicleDispatchMixin {
    @Inject(method = "render(Lnet/minecraft/world/entity/Entity;DDDFFLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;I)V",
            at = @At("HEAD"))
    private void unrealtrainmod$dispatch(Entity entity, double x, double y, double z, float yaw, float partialTick,
                                         PoseStack pose, MultiBufferSource buffers, int light, CallbackInfo ci) {
        VehicleQueuePotential.dispatch();
        IrisVehicleInstances.dispatch(entity);
        if (entity instanceof TrainEntity train) VehiclePartCulling.beginVehicle(train, pose.last().pose());
    }
}
