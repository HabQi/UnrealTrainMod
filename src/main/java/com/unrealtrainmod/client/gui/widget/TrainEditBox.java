/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.gui.widget;

import com.unrealtrainmod.client.gui.theme.GuiTheme;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.network.chat.Component;

public final class TrainEditBox extends EditBox {
    public TrainEditBox(Font font, int x, int y, int width, int height, Component message) {
        super(font, x, y, width, height, message);
    }

    @Override
    public void renderWidget(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        if (isBordered()) {
            GuiTheme.recessedEdge(graphics, getX() - 1, getY() - 1, width + 2, height + 2, isFocused());
            graphics.flush();
        }
        super.renderWidget(graphics, mouseX, mouseY, partialTick);
    }
}
