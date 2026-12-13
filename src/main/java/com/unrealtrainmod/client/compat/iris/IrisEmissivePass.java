/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.compat.iris;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandleProxies;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.IdentityHashMap;
import java.util.function.DoubleSupplier;
import java.util.function.IntSupplier;
import net.minecraft.client.renderer.ShaderInstance;
import org.lwjgl.opengl.GL20;

/** Draw-time light-layer markers and vehicle brightness, uploaded by Iris. */
public final class IrisEmissivePass {
    private static final String BRIGHTNESS = "rtmInteriorBrightness";
    private static MethodHandle register, registerBrightness;
    private static Object notifier;
    private static Object backgroundNotifier;
    private static Object brightnessNotifier;
    private static Runnable listener;
    private static Runnable backgroundListener;
    private static Runnable brightnessListener;
    private static boolean drawing, backgroundDrawing;
    private static float brightness = 1;
    enum Background {
        NONE, OVERLAY, FILL, MODEL_FILL;

        boolean usesFill() { return this == FILL || this == MODEL_FILL; }
    }
    private static final IdentityHashMap<ShaderInstance, Background> BACKGROUND_SUPPORT = new IdentityHashMap<>();

    private IrisEmissivePass() {}

    public static void setDrawing(boolean value) {
        if (drawing == value) return;
        drawing = value;
        if (listener != null) listener.run();
    }

    static void setBackgroundDrawing(boolean value) {
        if (backgroundDrawing == value) return;
        backgroundDrawing = value;
        if (backgroundListener != null) backgroundListener.run();
    }

    static void setInteriorBrightness(float value) {
        if (brightness == value) return;
        brightness = value;
        if (brightnessListener != null) brightnessListener.run();
    }

    static Background background(ShaderInstance shader) {
        if (shader == null) return Background.NONE;
        return BACKGROUND_SUPPORT.computeIfAbsent(shader, program -> {
            int id = program.getId();
            if (GL20.glGetUniformLocation(id, "rtmBackgroundLightPass") < 0) return Background.NONE;
            // The albedo sampler distinguishes additive material fill from source-over lamps.
            if (GL20.glGetUniformLocation(id, "colortex8") < 0) return Background.OVERLAY;
            return GL20.glGetUniformLocation(id, BRIGHTNESS) >= 0 ? Background.MODEL_FILL : Background.FILL;
        });
    }

    static boolean supportsBackground(ShaderInstance shader) {
        return background(shader) != Background.NONE;
    }

    static void clearBackgroundSupport() {
        BACKGROUND_SUPPORT.clear();
    }

    public static void registerUniforms(Object holder) {
        try {
            if (register == null) {
                var lookup = MethodHandles.lookup();
                var holderClass = Class.forName("net.irisshaders.iris.gl.uniform.DynamicUniformHolder");
                var notifierClass = Class.forName("net.irisshaders.iris.gl.state.ValueUpdateNotifier");
                notifier = notifier(notifierClass, "setListener");
                backgroundNotifier = notifier(notifierClass, "setBackgroundListener");
                brightnessNotifier = notifier(notifierClass, "setBrightnessListener");
                registerBrightness = lookup.unreflect(holderClass.getMethod("uniform1f",
                        String.class, DoubleSupplier.class, notifierClass));
                register = lookup.unreflect(holderClass.getMethod("uniform1i",
                        String.class, IntSupplier.class, notifierClass));
            }
            register.invoke(holder, "rtmEmissivePass", (IntSupplier) () -> drawing ? 1 : 0, notifier);
            register.invoke(holder, "rtmBackgroundLightPass", (IntSupplier) () -> backgroundDrawing ? 1 : 0, backgroundNotifier);
            registerBrightness.invoke(holder, BRIGHTNESS, (DoubleSupplier) () -> brightness, brightnessNotifier);
        } catch (Throwable exception) {
            throw new IllegalStateException("Cannot register UTM light-layer uniform with Iris", exception);
        }
    }

    private static Object notifier(Class<?> type, String setter) throws ReflectiveOperationException {
        return MethodHandleProxies.asInterfaceInstance(type, MethodHandles.lookup().findStatic(
                IrisEmissivePass.class, setter, MethodType.methodType(void.class, Runnable.class)));
    }

    // Iris invokes these through the notifier method handles created in registerUniforms.
    @SuppressWarnings("unused")
    private static void setListener(Runnable value) { listener = value; }

    @SuppressWarnings("unused")
    private static void setBackgroundListener(Runnable value) { backgroundListener = value; }

    @SuppressWarnings("unused")
    private static void setBrightnessListener(Runnable value) { brightnessListener = value; }
}
