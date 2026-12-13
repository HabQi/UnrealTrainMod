/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.blueprint;

import com.unrealtrainmod.blueprint.BlueprintDefinition;
import com.unrealtrainmod.client.gui.theme.GuiTheme;
import com.unrealtrainmod.wiring.WiringCatalog;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.ObjectSelectionList;
import net.minecraft.client.gui.navigation.CommonInputs;
import net.minecraft.network.chat.Component;

/** Selectable rows shared by the three object tabs and the overlapping endpoint picker. */
final class BlueprintPartList extends ObjectSelectionList<BlueprintPartList.Row> {
    BlueprintPartList(int x, int y, int width, int height) {
        super(Minecraft.getInstance(), width, height, y, 18);
        setX(x);
    }

    void addPart(BlueprintDefinition.Node node, String prefix, boolean selected, Runnable choose) {
        var model = WiringCatalog.find(node.model());
        String label = prefix + (model == null ? "? " + node.model() : model.name());
        addObject(() -> label, model == null, selected, choose);
    }

    void addObject(Supplier<String> label, boolean missing, boolean selected, Runnable choose) {
        var row = new Row(label, missing, choose);
        addEntry(row);
        if (selected) setSelected(row);
    }

    void revealSelection() {
        var row = getSelected();
        if (row != null) ensureVisible(row);
    }

    @Override protected void renderDecorations(GuiGraphics graphics, int mouseX, int mouseY) {
        var hovered = getHovered();
        var screen = Minecraft.getInstance().screen;
        if (hovered != null && screen != null) screen.setTooltipForNextRenderPass(hovered.getNarration());
    }

    @Override public int getRowWidth() { return width - 12; }
    @Override protected int getScrollbarPosition() { return getRight() - 7; }
    @Override protected void renderListBackground(GuiGraphics g) {
        GuiTheme.recessedPanel(g, getX(), getY(), width, height, GuiTheme.WELL, false);
        g.flush();
    }
    @Override protected void renderListSeparators(GuiGraphics g) { }

    @Override
    protected void renderSelection(GuiGraphics g, int top, int width, int height, int outerColor, int innerColor) {
        g.renderOutline(getRowLeft() - 1, top - 1, width, height + 2,
                isFocused() ? outerColor : GuiTheme.ACCENT);
    }

    final class Row extends ObjectSelectionList.Entry<Row> {
        private final Runnable choose;
        private final Supplier<String> label;
        private final boolean missing;
        Row(Supplier<String> label, boolean missing, Runnable choose) { this.choose = choose; this.label = label; this.missing = missing; }
        @Override public Component getNarration() { return Component.literal(label.get()); }
        @Override public boolean mouseClicked(double x, double y, int button) {
            if (button != 0) return false; choose.run(); return true;
        }
        @Override public boolean keyPressed(int key, int scanCode, int modifiers) {
            if (!CommonInputs.selected(key)) return false;
            choose.run();
            return true;
        }
        @Override public void render(GuiGraphics g, int index, int top, int left, int width, int height,
                                     int mx, int my, boolean hovered, float partial) {
            var font = Minecraft.getInstance().font;
            g.drawString(font, font.plainSubstrByWidth(label.get(), width - 4), left + 2, top + 4, missing ? 0xFFFF8888 : 0xFFD6E6F0);
        }
    }
}
