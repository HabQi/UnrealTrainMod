/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.track;

import com.unrealtrainmod.track.mesh.NativeDiamondLayout;

/** Native diamond assembly from independent r11 part resources. */
public final class NativeDiamondModels {
    private NativeDiamondModels() {}

    static ClientRailModelManager.Model prepare(ClientRailModelManager.Model original) {
        var parts = original.parts();
        var data = NativeDiamondRenderState.build(NativeDiamondLayout.example(), NativeTurnoutModels.sources(parts), null);
        return NativeTurnoutModels.preview(data, parts, original.padding());
    }
}
