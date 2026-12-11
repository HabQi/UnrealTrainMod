/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.gui.widget;

import com.unrealtrainmod.client.gui.theme.GuiTheme;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;

abstract class TrainSlider extends AbstractSliderButton {
    private static final int HANDLE_WIDTH = 8;

    TrainSlider(int x, int y, int width, int height, Component message, double value) {
        super(x, y, width, height, message, value);
    }

    @Override
    public void renderWidget(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        int x = getX(), y = getY();
        int handleX = x + (int) (value * (width - HANDLE_WIDTH));
        int opacity = Mth.ceil(alpha * 255.0F);
        GuiTheme.recessedPanel(graphics, x, y, width, height, GuiTheme.WELL, active && isFocused(), opacity);
        GuiTheme.button(graphics, handleX, y, HANDLE_WIDTH, height, active, isHoveredOrFocused(), opacity);
        graphics.flush();
        int color = active ? 0xFFFFFF : 0xA0A0A0;
        renderScrollingString(graphics, Minecraft.getInstance().font, 2, color | (opacity << 24));
    }
}
