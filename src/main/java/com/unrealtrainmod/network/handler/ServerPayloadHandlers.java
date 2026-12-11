/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.network.handler;

import com.unrealtrainmod.track.model.RailCatalog;
import com.unrealtrainmod.vehicle.VehicleCatalog;
import com.unrealtrainmod.UnrealTrainMod;
import com.unrealtrainmod.network.payload.CancelTrackConstructionPayload;
import com.unrealtrainmod.network.payload.ConfirmQuickTrackPayload;
import com.unrealtrainmod.network.payload.EditQuickTrackPayload;
import com.unrealtrainmod.network.payload.SelectRailModelPayload;
import com.unrealtrainmod.network.payload.RailModelSelectionResultPayload;
import com.unrealtrainmod.network.payload.ModelSelectionResultPayload;
import com.unrealtrainmod.network.payload.SelectTrainModelPayload;
import com.unrealtrainmod.registry.ModDataComponents;
import com.unrealtrainmod.network.payload.SetTrackCurvePayload;
import com.unrealtrainmod.track.construction.TrackConstructionManager;
import com.unrealtrainmod.track.construction.QuickTrackConstructionManager;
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

    public static void selectRailModel(SelectRailModelPayload payload, IPayloadContext context) {
        var player = context.player();
        var stack = player.getMainHandItem();
        var item = payload.quick() ? UnrealTrainMod.QUICK_TRACK_BUILDER.get() : UnrealTrainMod.RAIL_PLACER.get();
        var selection = new RailCatalog.Selection(payload.modelId(), payload.variant());
        var result = ModelSelectionResultPayload.Result.SUCCESS;
        if (!player.isAlive() || !player.hasPermissions(2)) {
            result = ModelSelectionResultPayload.Result.NO_PERMISSION;
        } else if (payload.hotbarSlot() < 0 || payload.hotbarSlot() > 8
                || player.getInventory().selected != payload.hotbarSlot() || !stack.is(item)) {
            result = ModelSelectionResultPayload.Result.INVALID_ITEM;
        } else if (selection.constructionType() == null || (payload.quick() && !selection.forOrdinaryTrack())) {
            result = ModelSelectionResultPayload.Result.UNKNOWN_MODEL;
        } else {
            stack.set(ModDataComponents.SELECTED_RAIL_MODEL.get(), payload.modelId());
            if (payload.variant() == null) stack.remove(ModDataComponents.SELECTED_RAIL_VARIANT.get());
            else stack.set(ModDataComponents.SELECTED_RAIL_VARIANT.get(), payload.variant());
            player.inventoryMenu.broadcastChanges();
        }
        context.reply(new RailModelSelectionResultPayload(payload.requestId(), result));
    }

    public static void selectTrainModel(SelectTrainModelPayload payload, IPayloadContext context) {
        var player = context.player();
        var stack = player.getItemInHand(payload.hand());
        var result = ModelSelectionResultPayload.Result.SUCCESS;
        if (!player.isAlive() || !player.mayBuild()) {
            result = ModelSelectionResultPayload.Result.NO_PERMISSION;
        } else if (payload.hotbarSlot() < 0 || payload.hotbarSlot() > 8
                || (payload.hand() == InteractionHand.MAIN_HAND && player.getInventory().selected != payload.hotbarSlot())
                || (!stack.is(UnrealTrainMod.VEHICLE_PLACER.get()) && !stack.is(UnrealTrainMod.VEHICLE.get()))
                || !BuiltInRegistries.ITEM.getKey(stack.getItem()).equals(payload.itemId())) {
            result = ModelSelectionResultPayload.Result.INVALID_ITEM;
        } else if (VehicleCatalog.find(payload.modelId()) == null) {
            result = ModelSelectionResultPayload.Result.UNKNOWN_MODEL;
        } else {
            stack.set(ModDataComponents.SELECTED_MODEL.get(), payload.modelId());
            player.inventoryMenu.broadcastChanges();
        }
        context.reply(new ModelSelectionResultPayload(payload.requestId(), result));
    }
}
