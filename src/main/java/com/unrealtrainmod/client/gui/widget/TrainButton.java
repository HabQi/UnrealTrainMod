/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.gui.widget;

import com.unrealtrainmod.client.gui.theme.GuiTheme;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.util.Mth;

public final class TrainButton extends Button {
    public TrainButton(Builder builder) {
        super(builder);
    }

    @Override
    protected void renderWidget(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        int opacity = Mth.ceil(alpha * 255.0F);
        GuiTheme.button(graphics, getX(), getY(), width, height, active, isHoveredOrFocused(), opacity);
        graphics.flush();
        renderString(graphics, Minecraft.getInstance().font, getFGColor() | (opacity << 24));
    }
}
