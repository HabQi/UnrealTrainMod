/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.track;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.unrealtrainmod.client.VertexBufferBinding;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ShaderInstance;
import net.neoforged.neoforge.client.GlStateBackup;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL20;

/**
 * One track draw pass: reuses RenderType, shader program and samplers across
 * consecutive cached meshes, then restores the caller's render state, program, textures and buffers.
 *
 * <p>Render types are still entered and left in submission order, and every mesh uploads its own
 * model-view matrix because the world renderer reuses a single mutable matrix instance.
 */
final class TrackRenderState implements AutoCloseable {
    // Samplers 0..2 are the surface, overlay and lightmap textures touched by the track render types.
    private static final int TEXTURE_UNITS = 3;

    private final TrackRenderStats stats;
    private final GlStateBackup previousState = new GlStateBackup();
    private final ShaderInstance previousShader = RenderSystem.getShader();
    private final float[] previousColor = RenderSystem.getShaderColor().clone();
    private final int previousProgram = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
    private final VertexBufferBinding vertexBinding = new VertexBufferBinding();
    private final int previousActiveTexture = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
    private final int[] previousShaderTextures = new int[TEXTURE_UNITS];
    private final int[] previousBoundTextures = new int[TEXTURE_UNITS];
    private final Matrix4f appliedProjection = new Matrix4f();
    private final Matrix4f appliedView = new Matrix4f();
    private RenderType activeType;
    private ShaderInstance appliedShader;
    private int appliedProgram = -1;
    private boolean projectionApplied;

    TrackRenderState(TrackRenderStats stats) {
        this.stats = stats;
        RenderSystem.backupGlState(previousState);
        for (int i = 0; i < TEXTURE_UNITS; i++) {
            previousShaderTextures[i] = RenderSystem.getShaderTexture(i);
            RenderSystem.activeTexture(GL13.GL_TEXTURE0 + i);
            previousBoundTextures[i] = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        }
        RenderSystem.activeTexture(previousActiveTexture);
    }

    /** Native quads: fixed face shading, no surface texture, the vertex format carries packed light. */
    boolean drawNative(VertexBuffer buffer, Matrix4f modelView, Matrix4f projection) {
        if (!begin(TrackRenderTypes.OPAQUE, VertexFormat.Mode.QUADS, modelView, projection)) return false;
        buffer.bind();
        buffer.draw();
        return true;
    }

    boolean drawMorph(VertexBuffer buffer, Matrix4f modelView, Matrix4f projection, float movement) {
        var uniform = TrackMorphShader.movement();
        if (uniform == null) return false;
        uniform.set(movement);
        if (!begin(TrackRenderTypes.MORPH, VertexFormat.Mode.QUADS, modelView, projection)) return false;
        uniform.upload();
        buffer.bind();
        buffer.draw();
        return true;
    }

    boolean prepareParts(RenderType type, Matrix4f modelView, Matrix4f projection) {
        return begin(type, VertexFormat.Mode.TRIANGLES, modelView, projection);
    }

    private boolean begin(RenderType type, VertexFormat.Mode mode, Matrix4f modelView, Matrix4f projection) {
        boolean typeChanged = type != activeType;
        if (typeChanged) {
            if (activeType != null) activeType.clearRenderState();
            type.setupRenderState();
            activeType = type;
            if (stats != null) stats.renderTypeSetup();
        }
        ShaderInstance shader = RenderSystem.getShader();
        if (shader == null) {
            endBatch();
            if (stats != null) stats.nativeFallback("shader_unavailable");
            return false;
        }
        if (shader != appliedShader || typeChanged) {
            // Refresh default uniforms and samplers whenever the shader or RenderType changes.
            shader.setDefaultUniforms(mode, modelView, projection, Minecraft.getInstance().getWindow());
            boolean programSwitch = shader != appliedShader && appliedProgram != -1 && appliedProgram != shader.getId();
            shader.apply();
            appliedShader = shader;
            appliedProgram = shader.getId();
            appliedProjection.set(projection);
            appliedView.set(modelView);
            projectionApplied = true;
            if (stats != null) stats.shaderBind(programSwitch);
            return true;
        }
        // Same program and render state: only the per-mesh model-view matrix changes.
        var viewUniform = shader.MODEL_VIEW_MATRIX;
        if (viewUniform != null && (!RailInstanceBuffer.OPTIMIZE || shader != RailInstanceShader.shader()
                || !appliedView.equals(modelView))) {
            viewUniform.set(modelView);
            viewUniform.upload();
            appliedView.set(modelView);
        }
        if (!projectionApplied || !appliedProjection.equals(projection)) {
            var projectionUniform = shader.PROJECTION_MATRIX;
            if (projectionUniform != null) {
                projectionUniform.set(projection);
                projectionUniform.upload();
            }
            appliedProjection.set(projection);
            projectionApplied = true;
        }
        return true;
    }

    /** Clears the active batch before restoring the caller's render state. */
    private void endBatch() {
        if (activeType != null) { activeType.clearRenderState(); activeType = null; }
        if (appliedShader != null) {
            appliedShader.clear();
            appliedShader = null;
        }
        projectionApplied = false;
    }

    @Override
    public void close() {
        long start = stats == null ? 0L : System.nanoTime();
        try {
            endBatch();
        } finally {
            vertexBinding.close();
            for (int i = 0; i < TEXTURE_UNITS; i++) {
                RenderSystem.setShaderTexture(i, previousShaderTextures[i]);
                RenderSystem.activeTexture(GL13.GL_TEXTURE0 + i);
                RenderSystem.bindTexture(previousBoundTextures[i]);
            }
            RenderSystem.activeTexture(previousActiveTexture);
            RenderSystem.setShader(() -> previousShader);
            GlStateManager._glUseProgram(previousProgram);
            RenderSystem.setShaderColor(previousColor[0], previousColor[1], previousColor[2], previousColor[3]);
            RenderSystem.restoreGlState(previousState);
            if (stats != null) stats.drawCleanup(System.nanoTime() - start);
        }
    }
}
