/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.renderer.preview;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.vertex.PoseStack;
import com.unrealtrainmod.client.compat.iris.IrisCompat;
import com.unrealtrainmod.client.model.LoadedModel;
import com.unrealtrainmod.client.renderer.ModelRenderQueue;
import com.unrealtrainmod.client.renderer.TrainModelRenderer;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.LightTexture;

/** Vehicle scene queue, independent of the world and rail previews. */
public final class TrainPreviewRenderer implements AutoCloseable {
    private final ModelRenderQueue queue = new ModelRenderQueue("preview", true);
    private final PreviewRenderer renderer = new PreviewRenderer();

    public boolean render(GuiGraphics graphics, int x, int y, int width, int height,
                          LoadedModel model, PreviewCamera camera) {
        if (!TrainModelRenderer.ready(model)) return false;
        queue.clear();
        try (var shaders = IrisCompat.previewShaders()) {
            renderer.render(graphics, x, y, width, height, model.bounds(), camera, pose -> draw(model, pose));
            return !queue.previewPending();
        } finally {
            queue.clear();
        }
    }

    public NativeImage capture(LoadedModel model) {
        if (!TrainModelRenderer.ready(model)) return null;
        queue.clear();
        try (var shaders = IrisCompat.previewShaders()) {
            return renderer.capture(model.bounds(), -90, 22, true,
                    PreviewRenderer.VEHICLE_THUMBNAIL_SAMPLE_SCALE, pose -> draw(model, pose));
        } finally {
            queue.clear();
        }
    }

    private boolean draw(LoadedModel model, PoseStack pose) {
        TrainModelRenderer.submitPreview(queue, model, pose, LightTexture.FULL_BRIGHT);
        if (queue.previewPending()) return false;
        queue.drawOpaque();
        queue.drawTranslucent();
        return true;
    }

    @Override
    public void close() {
        try { renderer.close(); }
        finally { queue.close(); }
    }
}
