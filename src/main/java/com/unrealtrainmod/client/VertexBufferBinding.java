/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.VertexBuffer;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL30;

/** Each scope owns its snapshot. Iris's full-screen pass owns its own single saved binding. */
public final class VertexBufferBinding implements AutoCloseable {
    private static VertexBuffer current;
    private static int currentVao;

    private final int vao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
    private final int array = GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
    private final VertexBuffer owner = vao == currentVao ? current : null;

    public static void bound(VertexBuffer buffer, int id) {
        current = buffer;
        currentVao = id;
    }

    public static void released(VertexBuffer buffer) {
        // Closing a buffer doesn't call unbind(). Iris may still retain it until the next bind.
        if (current == buffer) current = null;
    }

    @Override public void close() {
        // bind/unbind also update Iris's current VertexBuffer and invalidate BufferUploader.
        if (owner != null) {
            if (owner.isInvalid()) VertexBuffer.unbind();
            else owner.bind();
        } else if (vao == 0) {
            VertexBuffer.unbind();
        } else {
            // Raw VAOs (e.g. instancing) have no Minecraft owner.
            if (currentVao != 0) VertexBuffer.unbind();
            else BufferUploader.invalidate();
            GlStateManager._glBindVertexArray(vao);
        }
        GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, array);
        if (RenderDiagnostics.sampling()) {
            RenderDiagnostics.check("vao", owner != null && owner.isInvalid() ? 0 : vao,
                    GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING));
            RenderDiagnostics.check("arrayBuffer", array, GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING));
        }
    }
}
