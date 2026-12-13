/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.gui.widget;

import com.unrealtrainmod.client.VehicleInteriorBrightness;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import org.lwjgl.glfw.GLFW;

public final class InteriorBrightnessSlider extends TrainSlider {
    private static final int STEP = 5;
    public static final int WIDTH = VehicleInteriorBrightness.MAX / STEP + 8;
    private ResourceLocation modelId;
    private int percent;

    public InteriorBrightnessSlider() {
        super(0, 0, WIDTH, 20, Component.empty(), (double)VehicleInteriorBrightness.DEFAULT / VehicleInteriorBrightness.MAX);
    }

    public void select(ResourceLocation id, boolean supported) {
        modelId = id;
        active = supported;
        setTooltip(Tooltip.create(Component.translatable(supported
                ? "gui.unrealtrainmod.models.brightness_help" : "gui.unrealtrainmod.models.brightness_unavailable")));
        display(VehicleInteriorBrightness.percent(id));
    }

    private void display(int percent) {
        this.percent = percent;
        value = (double)percent / VehicleInteriorBrightness.MAX;
        updateMessage();
    }

    private void change(int percent) {
        display(percent);
        VehicleInteriorBrightness.set(modelId, percent);
    }

    public void reset() { change(VehicleInteriorBrightness.DEFAULT); }

    @Override
    protected void updateMessage() {
        setMessage(Component.translatable("gui.unrealtrainmod.models.brightness", percent + "%"));
    }

    @Override
    protected void applyValue() {
        change((int)Math.round(value * VehicleInteriorBrightness.MAX / STEP) * STEP);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (!active || !visible) return false;
        if (keyCode == GLFW.GLFW_KEY_LEFT || keyCode == GLFW.GLFW_KEY_RIGHT) {
            change(Math.clamp(percent + (keyCode == GLFW.GLFW_KEY_LEFT ? -STEP : STEP), 0, VehicleInteriorBrightness.MAX));
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }
}
