/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.compat.iris;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandleProxies;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.function.IntSupplier;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.ShaderInstance;
import org.lwjgl.opengl.GL20;

/** Draw-time light-layer marker, uploaded by Iris rather than direct writes to its shader programs. */
public final class IrisEmissivePass {
    private static MethodHandle register;
    private static Object notifier;
    private static Object backgroundNotifier;
    private static Runnable listener;
    private static Runnable backgroundListener;
    private static boolean drawing, backgroundDrawing, backgroundSupported;
    private static ShaderInstance backgroundShader;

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

    static boolean supportsBackground() {
        var shader = GameRenderer.getRendertypeEntityTranslucentEmissiveShader();
        if (shader != backgroundShader) {
            backgroundShader = shader;
            backgroundSupported = shader != null && GL20.glGetUniformLocation(shader.getId(), "rtmBackgroundLightPass") >= 0;
        }
        return backgroundSupported;
    }

    static void clearBackgroundSupport() {
        backgroundShader = null;
        backgroundSupported = false;
    }

    public static void registerUniforms(Object holder) {
        try {
            if (register == null) {
                var lookup = MethodHandles.lookup();
                var holderClass = Class.forName("net.irisshaders.iris.gl.uniform.DynamicUniformHolder");
                var notifierClass = Class.forName("net.irisshaders.iris.gl.state.ValueUpdateNotifier");
                notifier = MethodHandleProxies.asInterfaceInstance(notifierClass,
                        lookup.findStatic(IrisEmissivePass.class, "setListener",
                                MethodType.methodType(void.class, Runnable.class)));
                backgroundNotifier = MethodHandleProxies.asInterfaceInstance(notifierClass,
                        lookup.findStatic(IrisEmissivePass.class, "setBackgroundListener",
                                MethodType.methodType(void.class, Runnable.class)));
                register = lookup.unreflect(holderClass.getMethod("uniform1i",
                        String.class, IntSupplier.class, notifierClass));
            }
            register.invoke(holder, "rtmEmissivePass", (IntSupplier) () -> drawing ? 1 : 0, notifier);
            register.invoke(holder, "rtmBackgroundLightPass", (IntSupplier) () -> backgroundDrawing ? 1 : 0, backgroundNotifier);
        } catch (Throwable exception) {
            throw new IllegalStateException("Cannot register UTM light-layer uniform with Iris", exception);
        }
    }

    // Iris invokes these through the notifier method handles created in registerUniforms.
    @SuppressWarnings("unused")
    private static void setListener(Runnable value) { listener = value; }

    @SuppressWarnings("unused")
    private static void setBackgroundListener(Runnable value) { backgroundListener = value; }
}
