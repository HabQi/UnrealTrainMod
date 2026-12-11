/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.gui.theme;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.RenderType;

public final class GuiTheme {
    public static final int PADDING = 10;
    public static final int BORDER = 0xFF465668;
    public static final int ACCENT = 0xFF70C7CC;
    public static final int TEXT = 0xFFE5EDF3;
    public static final int MUTED = 0xFF9DAFBD;
    public static final int ERROR = 0xFFFF8A80;

    public static final int GRAPHITE = 0xFF34393D;
    public static final int RECESS = 0xFF24292D;
    public static final int WELL = 0xFF151A1E;
    public static final int BUTTON = 0xFF40474D;
    private static final int BEVEL_DARK = 0xFF161A1D;
    private static final int BEVEL_LIGHT = 0xFF5D666C;
    private static final int BEVEL_HIGHLIGHT = 0xFF818C93;

    private GuiTheme() {}

    public static void raisedPanel(GuiGraphics graphics, int x, int y, int width, int height, int color,
                                   boolean highlighted) {
        bevel(graphics, x, y, width, height, color, highlighted ? BEVEL_HIGHLIGHT : BEVEL_LIGHT, BEVEL_DARK);
    }

    public static void recessedPanel(GuiGraphics graphics, int x, int y, int width, int height, int color,
                                     boolean highlighted) {
        bevel(graphics, x, y, width, height, color, BEVEL_DARK, highlighted ? BEVEL_HIGHLIGHT : BEVEL_LIGHT);
    }

    public static void recessedPanel(GuiGraphics graphics, int x, int y, int width, int height, int color,
                                     boolean highlighted, int opacity) {
        bevel(graphics, x, y, width, height, withOpacity(color, opacity), withOpacity(BEVEL_DARK, opacity),
                withOpacity(highlighted ? BEVEL_HIGHLIGHT : BEVEL_LIGHT, opacity));
    }

    public static void recessedEdge(GuiGraphics graphics, int x, int y, int width, int height, boolean highlighted) {
        bevelEdge(graphics, x, y, width, height, BEVEL_DARK, highlighted ? BEVEL_HIGHLIGHT : BEVEL_LIGHT);
    }

    public static void window(GuiGraphics graphics, int x, int y, int width, int height, int headerHeight, int opacity) {
        if (width < 3 || height < 3) return;
        int right = x + width - 1, bottom = y + height - 1;
        int header = y + Math.clamp(headerHeight, 1, height - 2);
        fill(graphics, x + 1, y + 1, right, header, withOpacity(BUTTON, opacity));
        fill(graphics, x + 1, header, right, header + 1, withOpacity(WELL, opacity));
        fill(graphics, x + 1, header + 1, right, bottom, withOpacity(GRAPHITE, opacity));
        bevelEdge(graphics, x, y, width, height, withOpacity(BEVEL_LIGHT, opacity), withOpacity(BEVEL_DARK, opacity));
    }

    public static void button(GuiGraphics graphics, int x, int y, int width, int height,
                              boolean active, boolean highlighted, int opacity) {
        bevel(graphics, x, y, width, height, withOpacity(active ? BUTTON : GRAPHITE, opacity),
                withOpacity(active && highlighted ? BEVEL_HIGHLIGHT : BEVEL_LIGHT, opacity),
                withOpacity(BEVEL_DARK, opacity));
    }

    public static int withOpacity(int color, int opacity) {
        return (color & 0xFFFFFF) | (opacity << 24);
    }

    private static void bevel(GuiGraphics graphics, int x, int y, int width, int height, int color,
                              int topLeft, int bottomRight) {
        if (width < 2 || height < 2) return;
        fill(graphics, x + 1, y + 1, x + width - 1, y + height - 1, color);
        bevelEdge(graphics, x, y, width, height, topLeft, bottomRight);
    }

    private static void bevelEdge(GuiGraphics graphics, int x, int y, int width, int height,
                                  int topLeft, int bottomRight) {
        if (width < 2 || height < 2) return;
        int right = x + width, bottom = y + height;
        fill(graphics, x, y, right, y + 1, topLeft);
        fill(graphics, x, y + 1, x + 1, bottom - 1, topLeft);
        fill(graphics, right - 1, y + 1, right, bottom - 1, bottomRight);
        fill(graphics, x, bottom - 1, right, bottom, bottomRight);
    }

    /** Queues geometry in the GUI batch. Flush before changing scissor or drawing outside this batch. */
    public static void fill(GuiGraphics graphics, int x0, int y0, int x1, int y1, int color) {
        if (x0 == x1 || y0 == y1) return;
        int left = Math.min(x0, x1), right = Math.max(x0, x1);
        int top = Math.min(y0, y1), bottom = Math.max(y0, y1);
        var pose = graphics.pose().last().pose();
        var vertices = graphics.bufferSource().getBuffer(RenderType.gui());
        vertices.addVertex(pose, left, top, 0).setColor(color);
        vertices.addVertex(pose, left, bottom, 0).setColor(color);
        vertices.addVertex(pose, right, bottom, 0).setColor(color);
        vertices.addVertex(pose, right, top, 0).setColor(color);
    }

    public static void renderOutline(GuiGraphics graphics, int x, int y, int width, int height, int color) {
        fill(graphics, x, y, x + width, y + 1, color);
        fill(graphics, x, y + height - 1, x + width, y + height, color);
        fill(graphics, x, y + 1, x + 1, y + height - 1, color);
        fill(graphics, x + width - 1, y + 1, x + width, y + height - 1, color);
    }
}
