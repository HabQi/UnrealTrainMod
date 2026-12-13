/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.network.handler;

import com.unrealtrainmod.track.model.RailCatalog;
import com.unrealtrainmod.vehicle.VehicleCatalog;
import com.unrealtrainmod.UnrealTrainMod;
import com.unrealtrainmod.entity.TrainEntity;
import com.unrealtrainmod.network.payload.CancelTrackConstructionPayload;
import com.unrealtrainmod.network.payload.ChangeTrainModelPayload;
import com.unrealtrainmod.network.payload.ConfirmQuickTrackPayload;
import com.unrealtrainmod.network.payload.EditQuickTrackPayload;
import com.unrealtrainmod.network.payload.SelectRailModelPayload;
import com.unrealtrainmod.network.payload.RailModelSelectionResultPayload;
import com.unrealtrainmod.network.payload.ModelSelectionResultPayload;
import com.unrealtrainmod.network.payload.SelectTrainModelPayload;
import com.unrealtrainmod.network.payload.TurnoutSettingsPayload;
import com.unrealtrainmod.network.payload.TurnoutSettingsResultPayload;
import com.unrealtrainmod.registry.ModDataComponents;
import com.unrealtrainmod.registry.ModAttachments;
import com.unrealtrainmod.network.payload.SetTrackCurvePayload;
import com.unrealtrainmod.track.construction.TrackConstructionManager;
import com.unrealtrainmod.track.construction.QuickTrackConstructionManager;
import com.unrealtrainmod.track.construction.TurnoutConstructionManager;
import com.unrealtrainmod.train.TrainManager;
import com.unrealtrainmod.train.TrainConsist.StopReason;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.InteractionHand;
import net.neoforged.neoforge.network.handling.IPayloadContext;

public final class ServerPayloadHandlers {
    private ServerPayloadHandlers() {}

    public static void setTrackCurve(SetTrackCurvePayload payload, IPayloadContext context) {
        if (context.player() instanceof ServerPlayer player) TrackConstructionManager.setCurve(player, payload);
    }

    public static void cancelTrackConstruction(CancelTrackConstructionPayload payload, IPayloadContext context) {
        if (context.player() instanceof ServerPlayer player) TrackConstructionManager.cancelCurrentDraft(player);
    }

    public static void confirmQuickTrack(ConfirmQuickTrackPayload payload, IPayloadContext context) {
        if (context.player() instanceof ServerPlayer player) QuickTrackConstructionManager.confirm(player, payload);
    }

    public static void editQuickTrack(EditQuickTrackPayload payload, IPayloadContext context) {
        if (context.player() instanceof ServerPlayer player) QuickTrackConstructionManager.edit(player, payload);
    }

    public static void changeTurnoutSettings(TurnoutSettingsPayload payload, IPayloadContext context) {
        if (context.player() instanceof ServerPlayer player) {
            context.reply(new TurnoutSettingsResultPayload(payload.requestId(),
                    TurnoutConstructionManager.changeSettings(player, payload)));
        }
    }

    public static void selectRailModel(SelectRailModelPayload payload, IPayloadContext context) {
        var player = context.player();
        var stack = player.getMainHandItem();
        var item = payload.quick() ? UnrealTrainMod.QUICK_TRACK_BUILDER.get() : UnrealTrainMod.RAIL_PLACER.get();
        var result = ModelSelectionResultPayload.Result.SUCCESS;
        if (!player.isAlive() || player.isSpectator() || !player.hasPermissions(2)) {
            result = ModelSelectionResultPayload.Result.NO_PERMISSION;
        } else if (payload.hotbarSlot() < 0 || payload.hotbarSlot() > 8
                || player.getInventory().selected != payload.hotbarSlot() || !stack.is(item)) {
            result = ModelSelectionResultPayload.Result.INVALID_ITEM;
        } else if (!RailCatalog.contains(payload.modelId()) || (payload.quick() && RailCatalog.find(payload.modelId()) == null)) {
            result = ModelSelectionResultPayload.Result.UNKNOWN_MODEL;
        } else if (!payload.quick() && !RailCatalog.supportsTurnout(payload.modelId(), ModAttachments.chosenTurnoutType(player))) {
            result = ModelSelectionResultPayload.Result.WRONG_TURNOUT_TYPE;
        } else {
            stack.set(ModDataComponents.SELECTED_RAIL_MODEL.get(), payload.modelId());
            stack.remove(ModDataComponents.SELECTED_RAIL_VARIANT.get());
            player.inventoryMenu.broadcastChanges();
        }
        context.reply(new RailModelSelectionResultPayload(payload.requestId(), result));
    }

    public static void selectTrainModel(SelectTrainModelPayload payload, IPayloadContext context) {
        var player = context.player();
        var model = VehicleCatalog.find(payload.modelId());
        var stack = player.getItemInHand(payload.hand());
        var result = ModelSelectionResultPayload.Result.SUCCESS;
        if (!player.isAlive() || !player.mayBuild()) {
            result = ModelSelectionResultPayload.Result.NO_PERMISSION;
        } else if (payload.hotbarSlot() < 0 || payload.hotbarSlot() > 8
                || (payload.hand() == InteractionHand.MAIN_HAND && player.getInventory().selected != payload.hotbarSlot())
                || (!stack.is(UnrealTrainMod.VEHICLE_PLACER.get()) && !stack.is(UnrealTrainMod.VEHICLE.get()))
                || !BuiltInRegistries.ITEM.getKey(stack.getItem()).equals(payload.itemId())) {
            result = ModelSelectionResultPayload.Result.INVALID_ITEM;
        } else if (model == null || !model.supportsVariant(payload.livery())) {
            result = ModelSelectionResultPayload.Result.UNKNOWN_MODEL;
        } else {
            stack.set(ModDataComponents.SELECTED_MODEL.get(), payload.modelId());
            if (payload.livery().isEmpty()) stack.remove(ModDataComponents.VEHICLE_LIVERY.get());
            else stack.set(ModDataComponents.VEHICLE_LIVERY.get(), payload.livery());
            player.inventoryMenu.broadcastChanges();
        }
        context.reply(new ModelSelectionResultPayload(payload.requestId(), result));
    }

    public static void changeTrainModel(ChangeTrainModelPayload payload, IPayloadContext context) {
        if (!(context.player() instanceof ServerPlayer player)) return;
        var model = VehicleCatalog.find(payload.modelId());
        var level = player.serverLevel();
        var result = ModelSelectionResultPayload.Result.SUCCESS;
        StopReason failure = null;
        if (!player.isAlive() || player.isSpectator() || !player.mayBuild()) {
            result = ModelSelectionResultPayload.Result.NO_PERMISSION;
        } else if (!player.getMainHandItem().is(UnrealTrainMod.CROWBAR.get())) {
            result = ModelSelectionResultPayload.Result.INVALID_ITEM;
        } else if (!(level.getEntity(payload.vehicleId()) instanceof TrainEntity vehicle)
                || !payload.originalModel().equals(vehicle.getModelId()) || !player.canInteractWithEntity(vehicle, 1)
                || !level.mayInteract(player, vehicle.blockPosition())) {
            result = ModelSelectionResultPayload.Result.INVALID_TARGET;
        } else if (model == null || !model.supportsVariant(payload.livery())) {
            result = ModelSelectionResultPayload.Result.UNKNOWN_MODEL;
        } else {
            failure = TrainManager.get(level).changeModel(vehicle, payload.modelId());
            if (failure != null) result = ModelSelectionResultPayload.Result.TRAIN_STATE;
            else vehicle.setLivery(payload.livery());
        }
        context.reply(new ModelSelectionResultPayload(payload.requestId(), result, failure));
    }
}
