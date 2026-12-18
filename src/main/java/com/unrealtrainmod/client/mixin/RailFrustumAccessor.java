/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.mixin;

import net.minecraft.client.renderer.culling.Frustum;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(Frustum.class)
public interface RailFrustumAccessor {
    @Accessor("matrix") Matrix4f unrealtrainmod$matrix();
    @Accessor("camX") double unrealtrainmod$camX();
    @Accessor("camY") double unrealtrainmod$camY();
    @Accessor("camZ") double unrealtrainmod$camZ();
}
