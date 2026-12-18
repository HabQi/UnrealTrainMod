/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.mixin;

import com.mojang.blaze3d.vertex.VertexConsumer;
import com.unrealtrainmod.client.compat.iris.IrisVehicleInstances;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Include buffer requests made outside the model renderer, for example a train's name tag. */
@Pseudo
@Mixin(targets = "net.irisshaders.iris.layer.BufferSourceWrapper", remap = false)
public abstract class IrisVehicleBufferMixin {
    @Inject(method = "getBuffer(Lnet/minecraft/client/renderer/RenderType;)Lcom/mojang/blaze3d/vertex/VertexConsumer;",
            at = @At("HEAD"))
    private void unrealtrainmod$beforeBuffer(CallbackInfoReturnable<VertexConsumer> ci) {
        IrisVehicleInstances.beforeExternalDraw();
    }
}
