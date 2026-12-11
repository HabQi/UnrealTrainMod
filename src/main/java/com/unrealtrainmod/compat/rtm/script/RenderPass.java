/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.compat.rtm.script;

import com.unrealtrainmod.model.ModelLightLayer;

/** Numeric stages exposed to legacy vehicle scripts. */
public enum RenderPass {
    NORMAL(0, ModelLightLayer.BASE, -1), TRANSPARENT(1, ModelLightLayer.BASE, -1),
    LIGHT(2, ModelLightLayer.OFF, 0), LIGHT_FRONT(3, ModelLightLayer.HEAD, 1),
    LIGHT_BACK(4, ModelLightLayer.TAIL, 2);

    public final int id;
    private final ModelLightLayer layer;
    private final int lightMask;

    RenderPass(int id, ModelLightLayer layer, int lightMask) {
        this.id = id;
        this.layer = layer;
        this.lightMask = lightMask;
    }

    public ModelLightLayer layer() { return layer; }
    public int lightMask() { return lightMask; }

    boolean enabled(int lights) {
        return switch (this) {
            case NORMAL, TRANSPARENT -> true;
            case LIGHT -> lights == 0;
            case LIGHT_FRONT, LIGHT_BACK -> (lights & lightMask) != 0;
        };
    }
}
