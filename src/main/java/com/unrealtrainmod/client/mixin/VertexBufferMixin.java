/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.mixin;

import com.mojang.blaze3d.vertex.VertexBuffer;
import com.unrealtrainmod.client.VertexBufferBinding;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(VertexBuffer.class)
public abstract class VertexBufferMixin {
    @Shadow private int arrayObjectId;

    @Inject(method = "bind", at = @At("RETURN"))
    private void unrealtrainmod$bound(CallbackInfo ci) {
        VertexBufferBinding.bound((VertexBuffer)(Object)this, arrayObjectId);
    }

    @Inject(method = "unbind", at = @At("RETURN"))
    private static void unrealtrainmod$unbound(CallbackInfo ci) {
        VertexBufferBinding.bound(null, 0);
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void unrealtrainmod$release(CallbackInfo ci) {
        VertexBufferBinding.released((VertexBuffer)(Object)this);
    }
}
