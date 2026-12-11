/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.gui.screen;

import com.unrealtrainmod.UnrealTrainMod;
import com.unrealtrainmod.client.gui.base.BaseTrainScreen;
import com.unrealtrainmod.client.gui.theme.GuiTheme;
import com.unrealtrainmod.client.track.ClientTurnoutConstruction;
import com.unrealtrainmod.network.payload.TurnoutSettingsPayload;
import com.unrealtrainmod.network.payload.TurnoutSettingsResultPayload;
import com.unrealtrainmod.track.construction.TrackConstructionType;
import java.util.EnumMap;
import java.util.Locale;
import java.util.UUID;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.network.PacketDistributor;

public final class TurnoutSettingsScreen extends BaseTrainScreen {
    private static final String LABEL = "gui.unrealtrainmod.turnout_types.";
    private final int slot;
    private final ResourceKey<Level> dimension;
    private final EnumMap<TrackConstructionType, Button> kinds = new EnumMap<>(TrackConstructionType.class);
    private TrackConstructionType selected;
    private UUID pending;
    private Component status;
    private Button apply;
    private Button alternate;

    public TurnoutSettingsScreen(int slot, ResourceKey<Level> dimension, TrackConstructionType selected) {
        super(Component.translatable(LABEL + "title"));
        this.slot = slot;
        this.dimension = dimension;
        this.selected = selected;
    }

    @Override
    protected void buildWidgets() {
        kinds.clear();
        int width = Math.min(380, panelWidth - 2 * GuiTheme.PADDING);
        int x = left + (panelWidth - width) / 2;
        int column = (width - 6) / 2;
        var types = TrackConstructionType.values();
        for (int i = 0; i < types.length; i++) {
            var type = types[i];
            kinds.put(type, addRenderableWidget(Button.builder(kindLabel(type), button -> {
                selected = type;
                status = null;
                updateWidgets();
            }).bounds(x + (i % 2) * (column + 6), top + 32 + (i / 2) * 24, column, 20).build()));
        }
        int row = top + panelHeight - 28;
        alternate = addRenderableWidget(Button.builder(Component.translatable(LABEL + "alternate"), button -> {
            var revision = ClientTurnoutConstruction.INSTANCE.alternateRevision();
            if (revision != null) submit(null, revision);
        }).bounds(x, row, column, 20).build());
        apply = addRenderableWidget(Button.builder(Component.translatable(LABEL + "apply"), button -> submit(selected, null))
                .bounds(x + column + 6, row, column, 20).build());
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
        var player = minecraft.player;
        var level = minecraft.level;
        if (player == null || level == null || !level.dimension().equals(dimension) || !player.isAlive()
                || player.isSpectator() || !player.hasPermissions(2) || player.getInventory().selected != slot
                || !player.getMainHandItem().is(UnrealTrainMod.TURNOUT_BUILDER.get())) {
            onClose();
            return;
        }
        updateAlternate();
    }

    @Override
    protected void renderContents(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        if (pending != null || status != null) {
            var message = status == null ? Component.translatable("gui.unrealtrainmod.models.pending") : status;
            graphics.drawString(font, font.plainSubstrByWidth(message.getString(), panelWidth - 2 * GuiTheme.PADDING),
                    left + GuiTheme.PADDING, top + panelHeight - 42, status == null ? GuiTheme.MUTED : GuiTheme.ERROR, false);
        }
    }
}
