/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.network;

import com.unrealtrainmod.UnrealTrainMod;
import com.unrealtrainmod.entity.TrainEntity;
import com.unrealtrainmod.client.gui.screen.TrainModelScreen;
import com.unrealtrainmod.client.gui.screen.RailModelScreen;
import com.unrealtrainmod.client.gui.screen.TurnoutSettingsScreen;
import com.unrealtrainmod.network.TrackSyncEvent;
import com.unrealtrainmod.network.payload.RailModelSelectionResultPayload;
import com.unrealtrainmod.network.payload.TurnoutSettingsResultPayload;
import com.unrealtrainmod.registry.ModAttachments;
import net.minecraft.world.InteractionHand;
import com.unrealtrainmod.network.ModelSelectionResultEvent;
import net.minecraft.client.Minecraft;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;

public final class ClientPayloadHandlers {
    private ClientPayloadHandlers() {}

    public static void openModelSelector(PlayerInteractEvent.RightClickItem event) {
        var minecraft = Minecraft.getInstance();
        var player = event.getEntity();
        if (event.getLevel().isClientSide && player == minecraft.player && minecraft.screen == null
                && event.getHand() == InteractionHand.MAIN_HAND && player.hasPermissions(2) && !player.isSpectator()) {
            var stack = event.getItemStack();
            int slot = player.getInventory().selected;
            var dimension = event.getLevel().dimension();
            if (stack.is(UnrealTrainMod.TURNOUT_BUILDER.get())) {
                minecraft.setScreen(new TurnoutSettingsScreen(slot, dimension, ModAttachments.turnoutType(player)));
            } else if (stack.is(UnrealTrainMod.RAIL_PLACER.get())) {
                minecraft.setScreen(new RailModelScreen(slot, stack, dimension, ModAttachments.chosenTurnoutType(player)));
            }
        }
        if (event.getLevel().isClientSide && event.getEntity() == minecraft.player && minecraft.screen == null
                && (event.getItemStack().is(UnrealTrainMod.VEHICLE_PLACER.get())
                    || event.getItemStack().is(UnrealTrainMod.VEHICLE.get()))) {
            minecraft.setScreen(new TrainModelScreen(event.getHand(), event.getEntity().getInventory().selected, event.getItemStack(), event.getLevel().dimension()));
        }
    }

    public static void trackSelectionResult(TrackSyncEvent event) {
        if (event.payload() instanceof RailModelSelectionResultPayload payload
                && Minecraft.getInstance().screen instanceof RailModelScreen screen) screen.acceptResult(payload);
        else if (event.payload() instanceof TurnoutSettingsResultPayload payload
                && Minecraft.getInstance().screen instanceof TurnoutSettingsScreen screen) screen.acceptResult(payload);
    }

    public static void openTrainModelChange(PlayerInteractEvent.EntityInteract event) {
        var minecraft = Minecraft.getInstance();
        var player = event.getEntity();
        if (player == minecraft.player && minecraft.screen == null && player.isShiftKeyDown() && player.mayBuild()
                && event.getHand() == InteractionHand.MAIN_HAND && event.getItemStack().is(UnrealTrainMod.CROWBAR.get())
                && event.getTarget() instanceof TrainEntity train && train.getModelId() != null) {
            minecraft.setScreen(new TrainModelScreen(player.getInventory().selected, event.getItemStack(), train));
        }
    }

    public static void modelSelectionResult(ModelSelectionResultEvent event) {
        if (Minecraft.getInstance().screen instanceof TrainModelScreen screen) screen.acceptResult(event.payload());
    }
}
