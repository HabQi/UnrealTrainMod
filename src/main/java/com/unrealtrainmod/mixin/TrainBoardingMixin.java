/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.unrealtrainmod.entity.TrainEntity;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Entity.class)
public abstract class TrainBoardingMixin {
    @Shadow private Entity vehicle;
    @Unique private boolean unrealtrainmod$leftTrain;

    // The vehicle is cleared only after NeoForge accepts the dismount.
    @Inject(method = "removeVehicle", at = @At(value = "FIELD", opcode = Opcodes.PUTFIELD,
            target = "Lnet/minecraft/world/entity/Entity;vehicle:Lnet/minecraft/world/entity/Entity;"))
    private void unrealtrainmod$rememberDismount(CallbackInfo callback) {
        unrealtrainmod$leftTrain = (Object) this instanceof Player && vehicle instanceof TrainEntity;
    }

    @ModifyExpressionValue(method = "canRide", at = @At(value = "FIELD", opcode = Opcodes.GETFIELD,
            target = "Lnet/minecraft/world/entity/Entity;boardingCooldown:I"))
    private int unrealtrainmod$trainCooldown(int cooldown, Entity target) {
        return unrealtrainmod$leftTrain && target instanceof TrainEntity ? 0 : cooldown;
    }
}
