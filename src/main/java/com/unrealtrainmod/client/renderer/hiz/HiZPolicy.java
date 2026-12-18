/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.renderer.hiz;

import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector3f;

/** Independent per-consumer hysteresis. Historical results control cost only, never visibility. */
public final class HiZPolicy {
    public static final String VEHICLES = mode("vehicleMainHiZ");
    public static final String LIGHTS = VEHICLES.equals("off") ? "off" : mode("vehicleLightHiZ");
    public static final String RAILS = mode("railMainHiZ");

    private static String mode(String key) {
        return switch (System.getProperty("unrealtrainmod." + key, "auto")) {
            case "true", "on" -> "on";
            case "auto" -> "auto";
            default -> "off";
        };
    }

    private final String mode;
    private final Vector3f direction = new Vector3f();
    private Vec3 position;
    private float focal;
    private int lastFrame, streak, epoch;
    private boolean enabled;
    private int transitions;

    public HiZPolicy(String mode) { this.mode = mode; }

    public void begin(Matrix4f projection) {
        if (!automatic()) return;
        var camera = Minecraft.getInstance().gameRenderer.getMainCamera();
        var next = camera.getPosition();
        var look = camera.getLookVector();
        int frame = HiZDepth.frame();
        if (position != null && (frame - lastFrame > 8 || position.distanceToSqr(next) > 64
                || direction.dot(look) < 0.819f || Math.abs(projection.m11() - focal) > 0.15f * Math.abs(focal))) {
            reset();
        }
        position = next;
        direction.set(look);
        focal = projection.m11();
        lastFrame = frame;
    }

    public boolean automatic() { return mode.equals("auto"); }
    public boolean enabled() { return mode.equals("on") || enabled; }
    public int epoch() { return epoch; }
    public int transitions() { return transitions; }

    public void feedback(int generation, long before, long hidden) {
        if (!automatic() || generation != epoch || before <= 0) return;
        boolean change = enabled ? hidden * 100 <= before * 8 : hidden * 100 >= before * 20;
        streak = change ? streak + 1 : 0;
        if (streak < 2) return;
        enabled = !enabled;
        transitions++;
        epoch++;
        streak = 0;
    }

    public void reset() {
        if (enabled) transitions++;
        enabled = false;
        position = null;
        epoch++;
        streak = 0;
    }
}
