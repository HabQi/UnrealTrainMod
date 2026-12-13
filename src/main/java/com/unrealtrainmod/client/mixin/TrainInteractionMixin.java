/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.unrealtrainmod.client.TrainPicking;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(MultiPlayerGameMode.class)
public abstract class TrainInteractionMixin {
    // Subtracting the tick origin from a rendered hit would include the train's interpolation offset.
    @ModifyExpressionValue(method = "interactAt", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/phys/Vec3;subtract(DDD)Lnet/minecraft/world/phys/Vec3;"))
    private Vec3 unrealtrainmod$relativeHit(Vec3 original, Player player, Entity target, EntityHitResult hit,
                                           InteractionHand hand) {
        return hit instanceof TrainPicking.CrowbarHit trainHit && target == hit.getEntity()
                && hand == InteractionHand.MAIN_HAND ? trainHit.relativeHit() : original;
    }
}
