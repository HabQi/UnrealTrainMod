/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.gui.widget;

import com.unrealtrainmod.client.gui.theme.GuiTheme;
import com.unrealtrainmod.client.renderer.preview.PreviewCamera;
import com.unrealtrainmod.client.renderer.preview.PreviewLoad;
import com.unrealtrainmod.client.track.ClientRailModelManager;
import com.unrealtrainmod.client.track.RailPreviewRenderer;
import com.unrealtrainmod.track.model.NativeTurnoutCatalog;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.narration.NarratedElementType;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import org.lwjgl.glfw.GLFW;

public final class RailPreviewWidget extends AbstractWidget implements AutoCloseable {
    private final PreviewCamera camera;
    private final RailPreviewRenderer renderer = new RailPreviewRenderer();
    private final PreviewLoad load = new PreviewLoad();
    private ResourceLocation modelId;

    public RailPreviewWidget(PreviewCamera camera, ResourceLocation modelId) {
        super(0, 0, 100, 100, Component.translatable("gui.unrealtrainmod.rail_models.preview"));
        this.camera = camera;
        setModel(modelId);
        setTooltip(Tooltip.create(Component.translatable("gui.unrealtrainmod.preview.help")
                .append("\n").append(Component.translatable("gui.unrealtrainmod.rail_models.static"))));
    }

    public void setModel(ResourceLocation id) {
        renderer.clearMesh();
        modelId = id;
        resetCamera();
        var model = ClientRailModelManager.INSTANCE.model(id);
        boolean available = model != null && model.bounds() != null;
        load.selected(available);
        if (available) RailPreviewRenderer.requestTextures(model);
    }

    public boolean preparing() { return load.preparing(); }

    public void resetCamera() {
        if (NativeTurnoutCatalog.R11.equals(modelId) || NativeTurnoutCatalog.DIAMOND_R11.equals(modelId)
                || NativeTurnoutCatalog.DOUBLE_SLIP_R11.equals(modelId)) {
            camera.reset(RailPreviewRenderer.nativeYaw(modelId), 85);
        } else camera.reset();
    }

    @Override
    protected void renderWidget(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        GuiTheme.recessedPanel(graphics, getX(), getY(), width, height, GuiTheme.WELL, false);
        var model = ClientRailModelManager.INSTANCE.model(modelId);
        if (model == null || model.bounds() == null) {
            load.selected(false);
            renderer.clearMesh();
            graphics.flush();
            graphics.drawWordWrap(Minecraft.getInstance().font,
                    Component.translatable(modelId == null ? "gui.unrealtrainmod.rail_models.empty" : "gui.unrealtrainmod.rail_models.preview_missing"),
                    getX() + 8, getY() + 8, width - 16, modelId == null ? GuiTheme.MUTED : GuiTheme.ERROR);
        } else {
            boolean ready = renderer.render(graphics, getX() + 1, getY() + 1, width - 2, height - 2, model, camera);
            load.displayed(modelId, ready);
            if (!ready) {
                graphics.flush();
                graphics.drawWordWrap(Minecraft.getInstance().font, Component.translatable("gui.unrealtrainmod.preview.loading"),
                        getX() + 8, getY() + 8, width - 16, GuiTheme.MUTED);
            }
        }
        if (isFocused()) graphics.renderOutline(getX(), getY(), width, height, GuiTheme.ACCENT);
    }

    @Override
    protected void onDrag(double mouseX, double mouseY, double dragX, double dragY) {
        if (Screen.hasShiftDown()) camera.pan((float)(dragX / width * 2), (float)(-dragY / height * 2));
        else camera.rotate(dragX * 0.8, dragY * 0.8);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (!active || !visible || !isMouseOver(mouseX, mouseY)) return false;
        camera.setZoom(camera.zoom() * Math.pow(1.1, scrollY));
        return true;
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        switch (keyCode) {
            case GLFW.GLFW_KEY_LEFT -> camera.rotate(-5, 0);
            case GLFW.GLFW_KEY_RIGHT -> camera.rotate(5, 0);
            case GLFW.GLFW_KEY_UP -> camera.rotate(0, -5);
            case GLFW.GLFW_KEY_DOWN -> camera.rotate(0, 5);
            case GLFW.GLFW_KEY_EQUAL, GLFW.GLFW_KEY_KP_ADD -> camera.setZoom(camera.zoom() + 0.05);
            case GLFW.GLFW_KEY_MINUS, GLFW.GLFW_KEY_KP_SUBTRACT -> camera.setZoom(camera.zoom() - 0.05);
            case GLFW.GLFW_KEY_HOME -> resetCamera();
            default -> { return false; }
        }
        return true;
    }

    @Override
    protected void updateWidgetNarration(NarrationElementOutput output) {
        output.add(NarratedElementType.TITLE, getMessage());
        output.add(NarratedElementType.USAGE, Component.translatable("gui.unrealtrainmod.preview.help"));
    }

    @Override public void close() { renderer.close(); }
}
