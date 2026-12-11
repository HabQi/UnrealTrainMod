/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.blueprint;

import com.unrealtrainmod.blueprint.BlueprintManager;
import com.unrealtrainmod.blueprint.BlueprintPayloads;
import com.unrealtrainmod.client.gui.base.BaseTrainScreen;
import com.unrealtrainmod.client.gui.widget.TrainButton;
import com.unrealtrainmod.client.gui.widget.TrainEditBox;
import com.unrealtrainmod.item.BlueprintItem;
import com.unrealtrainmod.item.BlueprintPlacerItem;
import com.unrealtrainmod.network.payload.QuickTrackDraftPayload;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemContainerContents;

final class QuickBlueprintOptionsScreen extends BaseTrainScreen {
    private final ItemStack tool;
    private final ItemContainerContents contents;
    private final ItemStack blueprint;
    private final boolean alternating;
    private String spacingValue;
    private boolean startB;

    QuickBlueprintOptionsScreen(ItemStack tool, ItemStack blueprint, QuickTrackDraftPayload.BlueprintPreview preview) {
        super(Component.translatable("blueprint.quick_options"));
        this.tool = tool;
        this.contents = tool.get(DataComponents.CONTAINER);
        this.blueprint = blueprint;
        alternating = BlueprintItem.definition(blueprint).alternating();
        spacingValue = Double.toString(preview == null ? BlueprintManager.DEFAULT_SPACING : preview.spacing());
        startB = preview != null && preview.startB();
    }

    @Override
    protected void buildWidgets() {
        panelWidth = Math.min(panelWidth, 280);
        panelHeight = Math.min(panelHeight, 130);
        left = (width - panelWidth) / 2;
        top = (height - panelHeight) / 2;
        int x = left + 12, y = top + 65;
        int half = Math.min(122, (panelWidth - 32) / 2);
        var spacing = addRenderableWidget(new TrainEditBox(font, x, y, half, 20, Component.translatable("blueprint.placer.spacing")));
        spacing.setMaxLength(12);
        spacing.setValue(spacingValue);
        if (alternating) {
            addRenderableWidget(Button.builder(section(), button -> {
                startB = !startB;
                button.setMessage(section());
            }).bounds(x + half + 8, y, half, 20).build(TrainButton::new));
        }
        var apply = addRenderableWidget(Button.builder(Component.translatable("blueprint.placer.apply"), button -> apply())
                .bounds(x, y + 30, half, 20).build(TrainButton::new));
        apply.active = validSpacing();
        spacing.setResponder(value -> {
            spacingValue = value;
            apply.active = validSpacing();
        });
        addRenderableWidget(Button.builder(Component.translatable("gui.unrealtrainmod.close"), button -> onClose())
                .bounds(x + half + 8, y + 30, half, 20).build(TrainButton::new));
    }

    private Component section() {
        return Component.translatable(startB ? "blueprint.placer.start_b" : "blueprint.placer.start_a");
    }

    private boolean validSpacing() {
        try {
            double value = Double.parseDouble(spacingValue);
            return Double.isFinite(value) && value >= .01 && value <= 256;
        } catch (NumberFormatException exception) {
            return false;
        }
    }

    private void apply() {
        var player = Minecraft.getInstance().player;
        if (player == null || !validSpacing() || !holdingTool(player)) return;
        var options = new CompoundTag();
        options.putInt("Slot", player.getInventory().selected);
        options.putInt("BlueprintHash", BlueprintItem.definition(blueprint).save().hashCode());
        options.putDouble("Spacing", Double.parseDouble(spacingValue));
        options.putBoolean("StartB", startB);
        BlueprintClient.command(BlueprintPayloads.Action.QUICK_OPTIONS, options);
        onClose();
    }

    private boolean holdingTool(LocalPlayer player) {
        return player.isAlive() && player.getMainHandItem() == tool
                && tool.get(DataComponents.CONTAINER) == contents;
    }

    @Override
    public void tick() {
        var player = Minecraft.getInstance().player;
        if (player == null || !holdingTool(player)) onClose();
    }

    @Override
    protected void renderFrame(GuiGraphics graphics) {
        super.renderFrame(graphics);
        renderFooterSeparator(graphics, top + 90);
    }

    @Override
    protected void renderContents(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        graphics.drawString(font, BlueprintPlacerItem.blueprintName(blueprint), left + 12, top + 31, 0xFFFFFF, false);
        graphics.drawString(font, Component.translatable("blueprint.placer.spacing"), left + 12, top + 52, 0xCCCCCC, false);
    }
}
