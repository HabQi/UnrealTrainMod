/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.gui.screen;

import com.unrealtrainmod.UnrealTrainMod;
import com.unrealtrainmod.client.gui.base.BaseTrainScreen;
import com.unrealtrainmod.client.gui.theme.GuiTheme;
import com.unrealtrainmod.client.gui.widget.TrainButton;
import com.unrealtrainmod.client.track.ClientTurnoutConstruction;
import com.unrealtrainmod.network.payload.TurnoutSettingsPayload;
import com.unrealtrainmod.network.payload.TurnoutSettingsResultPayload;
import com.unrealtrainmod.track.construction.TrackConstructionType;
import java.util.EnumMap;
import java.util.Locale;
import java.util.UUID;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.network.PacketDistributor;

public final class TurnoutSettingsScreen extends BaseTrainScreen {
    private static final String LABEL = "gui.unrealtrainmod.turnout_types.";
    private static final int CHOICES_TOP = 32;
    private static final int BUTTON_HEIGHT = 20;
    private static final int ROW_GAP = 4;
    private static final int COLUMN_GAP = 6;
    private static final int LABEL_PADDING = 8;
    private final int slot;
    private final ResourceKey<Level> dimension;
    private final EnumMap<TrackConstructionType, Button> kinds = new EnumMap<>(TrackConstructionType.class);
    private TrackConstructionType selected;
    private UUID pending;
    private Component status;
    private Button apply;
    private Button alternate;
    private int statusY;

    public TurnoutSettingsScreen(int slot, ResourceKey<Level> dimension, TrackConstructionType selected) {
        super(Component.translatable(LABEL + "title"));
        this.slot = slot;
        this.dimension = dimension;
        this.selected = selected;
    }

    @Override
    protected void buildWidgets() {
        kinds.clear();
        var types = TrackConstructionType.values();
        var alternateLabel = Component.translatable(LABEL + "alternate");
        var applyLabel = Component.translatable(LABEL + "apply");
        int labelWidth = Math.max(font.width(alternateLabel), font.width(applyLabel));
        for (var type : types) labelWidth = Math.max(labelWidth, font.width(kindLabel(type)));
        int contentWidth = Math.max(font.width(title), 2 * (labelWidth + LABEL_PADDING) + COLUMN_GAP);
        panelWidth = Math.min(panelWidth, contentWidth + 2 * GuiTheme.PADDING);
        int rows = (types.length + 1) / 2;
        int choicesBottom = CHOICES_TOP + rows * (BUTTON_HEIGHT + ROW_GAP) - ROW_GAP;
        int statusOffset = choicesBottom + 6;
        int actionsOffset = statusOffset + font.lineHeight + 5;
        panelHeight = actionsOffset + BUTTON_HEIGHT + GuiTheme.PADDING;
        left = (width - panelWidth) / 2;
        top = (height - panelHeight) / 2;
        statusY = top + statusOffset;

        int column = (panelWidth - 2 * GuiTheme.PADDING - COLUMN_GAP) / 2;
        int x = left + GuiTheme.PADDING;
        for (int i = 0; i < types.length; i++) {
            var type = types[i];
            kinds.put(type, addRenderableWidget(Button.builder(kindLabel(type), button -> {
                selected = type;
                status = null;
                updateWidgets();
            }).bounds(x + (i % 2) * (column + COLUMN_GAP), top + CHOICES_TOP + (i / 2) * (BUTTON_HEIGHT + ROW_GAP),
                    column, BUTTON_HEIGHT).build(TrainButton::new)));
        }
        int row = top + actionsOffset;
        alternate = addRenderableWidget(Button.builder(alternateLabel, button -> {
            var revision = ClientTurnoutConstruction.INSTANCE.alternateRevision();
            if (revision != null) submit(null, revision);
        }).bounds(x, row, column, BUTTON_HEIGHT).build(TrainButton::new));
        apply = addRenderableWidget(Button.builder(applyLabel, button -> submit(selected, null))
                .bounds(x + column + COLUMN_GAP, row, column, BUTTON_HEIGHT).build(TrainButton::new));
        updateWidgets();
    }

    private Component kindLabel(TrackConstructionType type) {
        var name = Component.translatable(LABEL + "choice", Component.translatable(type.translationKey()), type.pointCount());
        return type == selected ? name.withStyle(ChatFormatting.GREEN) : name;
    }

    private void updateWidgets() {
        kinds.forEach((type, button) -> {
            button.active = pending == null;
            button.setMessage(kindLabel(type));
        });
        apply.active = pending == null;
        updateAlternate();
    }

    private void updateAlternate() {
        alternate.visible = selected == TrackConstructionType.SINGLE_CROSSOVER
                && ClientTurnoutConstruction.INSTANCE.alternateRevision() != null;
        alternate.active = alternate.visible && pending == null;
    }

    private void submit(TrackConstructionType kind, UUID alternateRevision) {
        if (pending != null) return;
        pending = UUID.randomUUID();
        status = null;
        updateWidgets();
        PacketDistributor.sendToServer(new TurnoutSettingsPayload(pending, dimension.location(), slot, kind, alternateRevision));
    }

    public void acceptResult(TurnoutSettingsResultPayload payload) {
        if (!payload.requestId().equals(pending)) return;
        pending = null;
        if (payload.result() == TurnoutSettingsResultPayload.Result.SUCCESS) {
            onClose();
        } else {
            status = Component.translatable(LABEL + payload.result().name().toLowerCase(Locale.ROOT));
            updateWidgets();
        }
    }

    @Override
    public void tick() {
        var client = Minecraft.getInstance();
        var player = client.player;
        var level = client.level;
        if (player == null || level == null || !level.dimension().equals(dimension) || !player.isAlive()
                || player.isSpectator() || !player.hasPermissions(2) || player.getInventory().selected != slot
                || !player.getMainHandItem().is(UnrealTrainMod.TURNOUT_BUILDER.get())) {
            onClose();
            return;
        }
        updateAlternate();
    }

    @Override
    protected void renderFrame(GuiGraphics graphics) {
        super.renderFrame(graphics);
        renderFooterSeparator(graphics, statusY - 3);
    }

    @Override
    protected void renderContents(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        var state = ClientTurnoutConstruction.INSTANCE;
        var message = pending != null ? Component.translatable("gui.unrealtrainmod.models.pending")
                : status != null ? status : selected == state.draftType() ? state.failureDetail() : null;
        if (message != null) {
            int x = left + GuiTheme.PADDING;
            int width = panelWidth - 2 * GuiTheme.PADDING;
            graphics.drawString(font, font.plainSubstrByWidth(message.getString(), width),
                    x, statusY, pending != null ? GuiTheme.MUTED : GuiTheme.ERROR, false);
            if (mouseX >= x && mouseX < x + width && mouseY >= statusY && mouseY < statusY + font.lineHeight
                    && font.width(message) > width) {
                setTooltipForNextRenderPass(message);
            }
        }
    }
}
