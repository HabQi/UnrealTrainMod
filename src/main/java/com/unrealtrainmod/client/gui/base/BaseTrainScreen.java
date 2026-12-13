/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.gui.base;

import com.unrealtrainmod.client.gui.theme.GuiTheme;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** Logical GUI coordinates only; subclasses rebuild widgets from their own retained draft state. */
public abstract class BaseTrainScreen extends Screen {
    protected int left;
    protected int top;
    protected int panelWidth;
    protected int panelHeight;

    protected BaseTrainScreen(Component title) { super(title); }

    public static int panelWidthFor(int screenWidth) {
        return Math.min(540, screenWidth - 12);
    }

    @Override
    protected final void init() {
        panelWidth = panelWidthFor(width);
        panelHeight = Math.min(330, height - 12);
        left = (width - panelWidth) / 2;
        top = (height - panelHeight) / 2;
        buildWidgets();
    }

    protected abstract void buildWidgets();

    @Override
    public void renderBackground(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        // Screen.render calls this before widgets; keep the custom background free of the vanilla blur pass.
        graphics.fill(0, 0, width, height, 0x88000000);
        renderFrame(graphics);
        graphics.flush();
        graphics.drawString(font, title, left + GuiTheme.PADDING, top + 10, GuiTheme.TEXT, false);
        renderContents(graphics, mouseX, mouseY, partialTick);
    }

    protected void renderFrame(GuiGraphics graphics) {
        GuiTheme.window(graphics, left, top, panelWidth, panelHeight, 27, 0xF2);
    }

    protected final void renderFooterSeparator(GuiGraphics graphics, int y) {
        if (y <= top + 27 || y >= top + panelHeight - 1) return;
        GuiTheme.fill(graphics, left + 1, y, left + panelWidth - 1, y + 1, GuiTheme.WELL);
    }

    protected abstract void renderContents(GuiGraphics graphics, int mouseX, int mouseY, float partialTick);

    @Override public boolean isPauseScreen() { return false; }
}
