/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.gui.widget;

import com.mojang.blaze3d.systems.RenderSystem;
import com.unrealtrainmod.UnrealTrainMod;
import java.util.Locale;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;

/** The panels and transparent track artwork are authored at four times GUI resolution. */
record NativeRailButton(ResourceLocation artwork, Component title, String code) {
    private static final String ROOT = "textures/gui/rail_buttons/";
    private static final ResourceLocation NORMAL = texture("normal");
    private static final ResourceLocation HOVER = texture("hover");
    private static final ResourceLocation SELECTED = texture("selected");

    private static ResourceLocation texture(String name) {
        return ResourceLocation.fromNamespaceAndPath(UnrealTrainMod.MODID, ROOT + name + ".png");
    }

    static NativeRailButton of(ResourceLocation id) {
        String path = id.getPath();
        return new NativeRailButton(texture(path),
                Component.translatable("gui.unrealtrainmod.rail_models.button." + path.replace('/', '.')),
                path.substring(path.lastIndexOf('/') + 1).toUpperCase(Locale.ROOT));
    }

    void render(GuiGraphics graphics, Font font, int x, int y, int width, int height, boolean hovered, boolean selected) {
        var panel = selected ? SELECTED : hovered ? HOVER : NORMAL;
        // Split just past the divider so a narrow list still has room for the label.
        int labelWidth = Math.clamp(width / 3, 43, 57);
        int padding = Math.min(8, (labelWidth - 36) / 2);
        int inset = Math.min(5, (width - labelWidth) / 16);
        int artWidth = width - labelWidth - 2 * inset - 1;
        int artHeight = Math.round(artWidth * 32f / 116);
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        try {
            graphics.blit(panel, x, y, labelWidth, height, 0, 0, 228, 144, 736, 144);
            graphics.blit(panel, x + labelWidth, y, width - labelWidth, height, 228, 0, 508, 144, 736, 144);
            graphics.blit(artwork, x + labelWidth + inset, y + (height - artHeight) / 2,
                    artWidth, artHeight, 0, 0, 464, 128, 464, 128);
        } finally {
            RenderSystem.disableBlend();
        }

        int textX = x + padding;
        int color = selected ? 0xFF9FF5EE : hovered ? 0xFFFFFFFF : 0xFFE6EDEF;
        float scale = Math.min(1, (float)(labelWidth - padding - 3) / font.width(title));
        var pose = graphics.pose();
        pose.pushPose();
        try {
            pose.translate(textX, y + 13 - font.lineHeight * scale / 2, 0);
            pose.scale(scale, scale, 1);
            graphics.drawString(font, title, 0, 0, color);
        } finally {
            pose.popPose();
        }
        graphics.fill(textX, y + 23, textX + 1, y + 28, selected ? 0xFF87D9D8 : 0xFF74858B);
        graphics.drawString(font, code, textX + 3, y + 22, selected ? 0xFFC1E4E5 : 0xFFAFBDC5, false);
    }
}
