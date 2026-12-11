/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.gui.widget;

import com.unrealtrainmod.client.gui.theme.GuiTheme;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractButton;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.network.chat.Component;

public final class TrainIconButton extends AbstractButton {
    public enum Icon { CONFIRM, RESET, CLOSE }

    private static final String[] CLOSE_GLYPH = {
            "##......##",
            "###....###",
            ".###..###.",
            "..######..",
            "...####...",
            "...####...",
            "..######..",
            ".###..###.",
            "###....###",
            "##......##"
    };
    private static final String[] RESET_GLYPH = {
            "....####..",
            "...##..##.",
            "#.##....##",
            "###......#",
            "#####....#",
            ".........#",
            ".........#",
            "..#.....##",
            "...##..##.",
            "....####.."
    };
    private static final int LABEL_OFFSET = 22;

    private final Icon icon;
    private final Runnable action;

    public TrainIconButton(int x, int y, int width, Component label, Icon icon, Runnable action) {
        super(x, y, width, 20, label);
        this.icon = icon;
        this.action = action;
        setTooltip(Tooltip.create(label));
    }

    @Override public void onPress() { action.run(); }

    @Override
    protected void renderWidget(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        int color = active ? GuiTheme.TEXT : GuiTheme.MUTED;
        boolean hasLabel = width > 26;
        GuiTheme.button(graphics, getX(), getY(), width, height, active, isHoveredOrFocused(), 0xFF);
        switch (icon) {
            case CONFIRM -> {
                int x = getX() + 6, y = getY() + 6;
                for (int i = 0; i < 4; i++) GuiTheme.fill(graphics, x + i, y + 4 + i, x + i + 2, y + 6 + i, color);
                for (int i = 0; i < 7; i++) GuiTheme.fill(graphics, x + 3 + i, y + 7 - i, x + 5 + i, y + 9 - i, color);
            }
            case CLOSE -> renderCenteredGlyph(graphics, CLOSE_GLYPH, hasLabel ? LABEL_OFFSET : width, color);
            case RESET -> renderCenteredGlyph(graphics, RESET_GLYPH, hasLabel ? LABEL_OFFSET : width, color);
        }
        graphics.flush();
        if (hasLabel) {
            renderScrollingString(graphics, Minecraft.getInstance().font, getMessage(),
                    getX() + LABEL_OFFSET, getY(), getRight() - 5, getBottom(), color);
        }
        if (isFocused()) graphics.renderOutline(getX(), getY(), width, height, GuiTheme.ACCENT);
    }

    private void renderCenteredGlyph(GuiGraphics graphics, String[] glyph, int areaWidth, int color) {
        int x = getX() + (areaWidth - glyph[0].length()) / 2;
        int y = getY() + (height - glyph.length) / 2;
        for (String row : glyph) {
            for (int column = 0; column < row.length(); column++) {
                if (row.charAt(column) == '#') GuiTheme.fill(graphics, x + column, y, x + column + 1, y + 1, color);
            }
            y++;
        }
    }

    @Override
    protected void updateWidgetNarration(NarrationElementOutput output) { defaultButtonNarrationText(output); }
}
