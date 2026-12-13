/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.item;

import com.unrealtrainmod.entity.TrainEntity;
import com.unrealtrainmod.train.TrainCarEnd;
import com.unrealtrainmod.train.TrainManager;
import com.unrealtrainmod.train.TrainConsist.StopReason;
import com.unrealtrainmod.vehicle.VehicleCatalog;
import com.unrealtrainmod.vehicle.VehiclePicking;
import com.unrealtrainmod.vehicle.VehiclePose;
import java.util.List;
import java.util.Locale;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.phys.Vec3;

public final class CrowbarItem extends Item {
    public CrowbarItem(Properties properties) { super(properties); }

    public InteractionResult useOnTrain(Player player, TrainEntity entity, Vec3 relativeHit) {
        if (player.isSpectator() || !player.mayBuild()) return InteractionResult.FAIL;
        if (entity.level() instanceof ServerLevel server) {
            // The vanilla packet carries a world-axis displacement from the entity origin.
            if (!Double.isFinite(relativeHit.lengthSqr()) || !entity.position().add(relativeHit)
                    .closerThan(player.getEyePosition(), player.entityInteractionRange() + 1)) return InteractionResult.FAIL;
            var id = entity.getModelId();
            var model = VehicleCatalog.find(id);
            if (model == null) {
                player.displayClientMessage(Component.translatable("commands.unrealtrainmod.train.state.missing_model"), true);
                return InteractionResult.FAIL;
            }
            var local = VehiclePicking.local(relativeHit, VehiclePose.Body.rotation(entity.getYRot(), entity.getXRot()));
            if (!VehicleCatalog.picking(id).containsCrowbarHit(entity.getRailPose(), local)) return InteractionResult.FAIL;
            // Both couplers share X and Y. The longitudinal midpoint separates their nearest halves.
            var spec = model.motionSpec();
            var end = local.z >= (spec.frontCouplerOffset() + spec.rearCouplerOffset()) * 0.5
                    ? TrainCarEnd.FRONT : TrainCarEnd.REAR;
            try {
                var manager = TrainManager.get(server);
                StopReason failure = null;
                String action;
                if (manager.couplingPeer(entity, end) != null) {
                    failure = manager.uncouple(entity, end);
                    action = "uncoupled";
                } else {
                    entity.setCouplingEnabled(end, !entity.isCouplingEnabled(end));
                    action = entity.isCouplingEnabled(end) ? "enabled" : "disabled";
                }
                var endName = Component.translatable("item.unrealtrainmod.crowbar.end." + end.name().toLowerCase(Locale.ROOT));
                player.displayClientMessage(failure == null
                        ? Component.translatable("item.unrealtrainmod.crowbar." + action, endName)
                        : Component.translatable("commands.unrealtrainmod.train.state." + failure.name().toLowerCase(Locale.ROOT)), true);
            } catch (TrainManager.StateException exception) {
                player.displayClientMessage(Component.translatable("commands.unrealtrainmod.train.state."
                        + exception.reason().name().toLowerCase(Locale.ROOT)), true);
            }
        }
        return InteractionResult.sidedSuccess(entity.level().isClientSide);
    }

    @Override
    public void appendHoverText(ItemStack stack, TooltipContext context, List<Component> lines, TooltipFlag flags) {
        lines.add(Component.translatable("item.unrealtrainmod.crowbar.tooltip"));
    }
}
