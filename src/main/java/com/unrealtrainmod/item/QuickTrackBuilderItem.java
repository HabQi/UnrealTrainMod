/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.item;

import com.unrealtrainmod.track.construction.QuickTrackConstructionManager;
import java.util.List;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResultHolder;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.level.Level;

public final class QuickTrackBuilderItem extends Item {
    public static final String CONFIRM_KEY = "key.unrealtrainmod.quick_track.confirm";
    public static final String MODEL_KEY = "key.unrealtrainmod.quick_track.model";
    public static final String DELETE_KEY = "key.unrealtrainmod.quick_track.delete";
    public static final String UNDO_KEY = "key.unrealtrainmod.quick_track.undo";

    public QuickTrackBuilderItem(Properties properties) { super(properties); }

    @Override
    public InteractionResultHolder<ItemStack> use(Level level, Player player, InteractionHand hand) {
        var stack = player.getItemInHand(hand);
        if (hand != InteractionHand.MAIN_HAND) return InteractionResultHolder.pass(stack);
        if (player instanceof ServerPlayer serverPlayer) QuickTrackConstructionManager.use(serverPlayer);
        return InteractionResultHolder.sidedSuccess(stack, level.isClientSide);
    }

    @Override
    public void appendHoverText(ItemStack stack, TooltipContext context, List<Component> lines, TooltipFlag flags) {
        RailPlacerItem.appendSelectionTooltip(stack, lines);
        String prefix = "item.unrealtrainmod.quick_track_builder.";
        lines.add(Component.translatable(prefix + "select").withStyle(ChatFormatting.GRAY));
        lines.add(Component.translatable(prefix + "keys", Component.keybind(MODEL_KEY), Component.keybind(CONFIRM_KEY))
                .withStyle(ChatFormatting.GRAY));
        lines.add(Component.translatable(prefix + "edit", Component.keybind(DELETE_KEY), Component.keybind(UNDO_KEY))
                .withStyle(ChatFormatting.GRAY));
        lines.add(Component.translatable(prefix + "limits").withStyle(ChatFormatting.GRAY));
    }
}
