/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.blueprint;

import com.unrealtrainmod.UnrealTrainMod;
import com.unrealtrainmod.client.gui.base.BaseTrainScreen;
import com.unrealtrainmod.client.gui.theme.GuiTheme;
import com.unrealtrainmod.client.gui.widget.TrainButton;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

/** Both choices are local to this session until the editor saves its first draft. */
final class BlueprintSetupScreen extends BaseTrainScreen {
    private final int slot;
    private final ResourceKey<Level> dimension;
    private Boolean requireRails, alternating;
    private Button withRails, withoutRails, single, alternate, enter;
    private int columnWidth, firstX, secondX, railY, sectionY;

    BlueprintSetupScreen(int slot, ResourceKey<Level> dimension) {
        super(label("title"));
        this.slot = slot;
        this.dimension = dimension;
    }

    private static Component label(String key) {
        return Component.translatable("blueprint.setup." + key);
    }

    @Override protected void buildWidgets() {
        panelWidth = Math.min(panelWidth, 372);
        panelHeight = Math.min(panelHeight, 226);
        left = (width - panelWidth) / 2;
        top = (height - panelHeight) / 2;
        columnWidth = (panelWidth - 32) / 2;
        firstX = left + 12;
        secondX = firstX + columnWidth + 8;
        railY = top + (panelHeight < 206 ? 43 : 48);
        sectionY = top + Math.max(90, panelHeight / 2 + 3);
        withRails = choice(firstX, railY, "required", () -> requireRails = true);
        withoutRails = choice(secondX, railY, "optional", () -> requireRails = false);
        single = choice(firstX, sectionY, "single", () -> alternating = false);
        alternate = choice(secondX, sectionY, "alternating", () -> alternating = true);
        int footer = top + panelHeight - 30;
        button(firstX, footer, "cancel", this::onClose);
        enter = button(secondX, footer, "enter", () ->
                minecraft.setScreen(new BlueprintEditorScreen(slot, dimension, requireRails, alternating)));
        updateChoices();
    }

    private Button button(int x, int y, String key, Runnable action) {
        return addRenderableWidget(Button.builder(label(key), button -> action.run())
                .bounds(x, y, columnWidth, 20).build(TrainButton::new));
    }

    private Button choice(int x, int y, String key, Runnable action) {
        return button(x, y, key, () -> {
            action.run();
            updateChoices();
        });
    }

    private void updateChoices() {
        select(withRails, Boolean.TRUE.equals(requireRails));
        select(withoutRails, Boolean.FALSE.equals(requireRails));
        select(single, Boolean.FALSE.equals(alternating));
        select(alternate, Boolean.TRUE.equals(alternating));
        enter.active = requireRails != null && alternating != null;
    }

    private static void select(Button button, boolean selected) {
        button.active = !selected;
        button.setFGColor(selected ? GuiTheme.ACCENT : GuiTheme.TEXT);
    }

    @Override protected void renderFrame(GuiGraphics graphics) {
        super.renderFrame(graphics);
        if (panelHeight >= 206) renderFooterSeparator(graphics, sectionY - 24);
        renderFooterSeparator(graphics, top + panelHeight - 38);
    }

    @Override protected void renderContents(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        g.drawString(font, label("rail_question"), firstX, railY - 14, GuiTheme.TEXT, false);
        caption(g, firstX, UnrealTrainMod.QUICK_TRACK_BUILDER.get().getDescription());
        caption(g, secondX, UnrealTrainMod.BLUEPRINT_PLACER.get().getDescription());
        g.drawString(font, label("section_question"), firstX, sectionY - 14, GuiTheme.TEXT, false);
        if (panelHeight >= 206) {
            sequence(g, firstX, false);
            sequence(g, secondX, true);
        }
        g.drawString(font, label("locked"), firstX, top + panelHeight - 54, 0xFFFFDD88, false);
    }

    private void caption(GuiGraphics g, int x, Component caption) {
        int y = railY + (panelHeight < 206 ? 22 : 25);
        g.drawString(font, caption, x + (columnWidth - font.width(caption)) / 2, y, GuiTheme.MUTED, false);
    }

    private void sequence(GuiGraphics g, int x, boolean ab) {
        int y = sectionY + 27;
        int step = Math.min(32, (columnWidth - 20) / 3);
        int start = x + (columnWidth - 3 * step) / 2;
        for (int i = 0; i < 4; i++) {
            int center = start + i * step;
            boolean b = ab && i % 2 == 1;
            if (i > 0) g.hLine(center - step + 7, center - 7, y + 4, GuiTheme.BORDER);
            g.drawString(font, b ? "B" : "A", center - 3, y, b ? 0xFFFFAA55 : GuiTheme.ACCENT, false);
        }
    }

    @Override public void tick() {
        if (!BlueprintClient.canEdit(slot, dimension)) onClose();
    }
}
