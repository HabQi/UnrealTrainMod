/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.unrealtrainmod.client.TrainPicking;
import com.unrealtrainmod.entity.TrainEntity;
import java.util.function.Predicate;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(GameRenderer.class)
public abstract class TrainPickingMixin {
    @WrapOperation(method = "pick(Lnet/minecraft/world/entity/Entity;DDF)Lnet/minecraft/world/phys/HitResult;",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/projectile/ProjectileUtil;getEntityHitResult("
                    + "Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/phys/Vec3;Lnet/minecraft/world/phys/Vec3;"
                    + "Lnet/minecraft/world/phys/AABB;Ljava/util/function/Predicate;D)Lnet/minecraft/world/phys/EntityHitResult;"))
    private EntityHitResult unrealtrainmod$pickTrains(Entity camera, Vec3 start, Vec3 end, AABB area,
            Predicate<Entity> filter, double limit, Operation<EntityHitResult> original,
            Entity view, double blockReach, double entityReach, float partialTick) {
        Predicate<Entity> others = entity -> !(entity instanceof TrainEntity) && filter.test(entity);
        var hit = original.call(camera, start, end, area, others, limit);
        return TrainPicking.pick(camera, start, end, filter, entityReach, partialTick, hit);
    }
}
