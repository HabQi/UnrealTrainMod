/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.texture;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.unrealtrainmod.client.RenderDiagnostics;
import org.lwjgl.opengl.GL11;

/** NativeImage uploads change context-wide unpack parameters, including the source row offset. */
public final class TextureUploadState implements AutoCloseable {
    private final int active = GlStateManager._getActiveTexture();
    private final int bound = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
    private final int alignment = GL11.glGetInteger(GL11.GL_UNPACK_ALIGNMENT);
    private final int rowLength = GL11.glGetInteger(GL11.GL_UNPACK_ROW_LENGTH);
    private final int skipRows = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_ROWS);
    private final int skipPixels = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_PIXELS);

    @Override public void close() {
        GlStateManager._pixelStore(GL11.GL_UNPACK_ALIGNMENT, alignment);
        GlStateManager._pixelStore(GL11.GL_UNPACK_ROW_LENGTH, rowLength);
        GlStateManager._pixelStore(GL11.GL_UNPACK_SKIP_ROWS, skipRows);
        GlStateManager._pixelStore(GL11.GL_UNPACK_SKIP_PIXELS, skipPixels);
        RenderSystem.activeTexture(active);
        RenderSystem.bindTexture(bound);
        if (RenderDiagnostics.sampling()) {
            RenderDiagnostics.check("texture2D", bound, GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D));
            RenderDiagnostics.check("alignment", alignment, GL11.glGetInteger(GL11.GL_UNPACK_ALIGNMENT));
            RenderDiagnostics.check("rowLength", rowLength, GL11.glGetInteger(GL11.GL_UNPACK_ROW_LENGTH));
            RenderDiagnostics.check("skipRows", skipRows, GL11.glGetInteger(GL11.GL_UNPACK_SKIP_ROWS));
            RenderDiagnostics.check("skipPixels", skipPixels, GL11.glGetInteger(GL11.GL_UNPACK_SKIP_PIXELS));
        }
    }
}
