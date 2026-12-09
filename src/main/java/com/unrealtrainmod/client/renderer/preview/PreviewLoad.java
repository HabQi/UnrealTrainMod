/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.renderer.preview;

import com.unrealtrainmod.client.ClientConfig;
import net.minecraft.resources.ResourceLocation;
import org.slf4j.LoggerFactory;

/** Gives the selected interactive preview priority over newly generated thumbnails. */
public final class PreviewLoad {
    private boolean preparing;
    private long selectedAt;

    public void selected(boolean available) {
        preparing = available;
        selectedAt = available ? System.nanoTime() : 0;
    }

    public boolean preparing() { return preparing; }

    public void displayed(ResourceLocation model, boolean ready) {
        preparing = !ready;
        if (!ready || selectedAt == 0) return;
        if (ClientConfig.LOG_TRACK_RENDER_STATS.getAsBoolean() || ClientConfig.LOG_VEHICLE_INSTANCING_STATS.getAsBoolean()) {
            LoggerFactory.getLogger("UnrealTrainMod/Preparation").info("Selected model preview: model={} readyMs={}",
                    model, (System.nanoTime() - selectedAt) / 1_000_000.0);
        }
        selectedAt = 0;
    }
}
