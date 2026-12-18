/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.track;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.unrealtrainmod.client.ClientModelManager;
import com.unrealtrainmod.client.StaticModelShader;
import java.io.IOException;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.ShaderInstance;
import net.neoforged.neoforge.client.event.RegisterShadersEvent;
import org.lwjgl.opengl.GL20;
import org.slf4j.LoggerFactory;

/** Native model tracks use the same lighting for indexed instances and expanded static pages. */
public final class RailInstanceShader {
    private static ShaderInstance shader, staticShader;
    private static int poses, lights, first, stride;
    static boolean baseInstance;
    private RailInstanceShader() {}
    static ShaderInstance shader() { return shader; }
    static ShaderInstance staticShader() {
        return staticShader != null ? staticShader : GameRenderer.getRendertypeEntityCutoutShader();
    }

    public static void register(RegisterShadersEvent event) {
        shader = null;
        staticShader = null;
        try {
            event.registerShader(new ShaderInstance(event.getResourceProvider(),
                    ClientModelManager.id("rail_static"), DefaultVertexFormat.NEW_ENTITY), loaded -> staticShader = loaded);
        } catch (IOException | RuntimeException failure) {
            LoggerFactory.getLogger(RailInstanceShader.class).warn("Cannot load static rail shader, using entity cutout", failure);
        }
        if (!RailInstanceBuffer.ENABLED) return;
        try {
            event.registerShader(new ShaderInstance(event.getResourceProvider(),
                    ClientModelManager.id("rail_instance"), StaticModelShader.FORMAT), loaded -> {
                int program = loaded.getId();
                poses = GL20.glGetUniformLocation(program, "RailPoses");
                lights = GL20.glGetUniformLocation(program, "RailLights");
                first = GL20.glGetUniformLocation(program, "RailFirstMDI");
                baseInstance = first >= 0;
                if (!baseInstance) first = GL20.glGetUniformLocation(program, "RailFirst");
                stride = GL20.glGetUniformLocation(program, "RailStride");
                if (poses >= 0 && lights >= 0 && first >= 0 && stride >= 0) shader = loaded;
                else LoggerFactory.getLogger(RailInstanceShader.class).warn("Missing rail uniforms, using static pages");
            });
        } catch (IOException | RuntimeException failure) {
            LoggerFactory.getLogger(RailInstanceShader.class).warn("Cannot load rail shader, using static pages", failure);
        }
    }

    static void draw(SharedRailPart part, RailInstanceBuffer page, int start, int count,
                     RailInstanceBuffer.Indirect indirect, RailInstanceBuffer.Binding binding) {
        binding.bind(page, 3, 4, indirect);
        binding.uniforms(shader.getId(), poses, first, stride, lights, 3, 4,
                indirect == null ? start : indirect.first(), part.source.colors().length);
        if (binding.bindSource(part.gpu)) part.gpu.bindIndexedSource();
        long startDraw = binding.startDraw();
        if (indirect != null) indirect.draw(true);
        else part.gpu.drawRailInstances(part.source.indices().length, count);
        binding.endDraw(startDraw, indirect != null);
    }
}
