/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.track;

import com.unrealtrainmod.track.mesh.NativeCrossoverLayout;
import com.unrealtrainmod.track.mesh.RailMeshAccumulator;

/** The 3D preview assembles the whole model without preparing world chunk partitions. */
public final class NativeCrossoverModels {
    public static final String RECIPE = "native-scissors-20-ranked-switch-links";
    private NativeCrossoverModels() {}
    static ClientRailModelManager.Model prepare(ClientRailModelManager.Model original) {
        return prepare(original, NativeCrossoverLayout.Kind.SCISSORS);
    }
    static ClientRailModelManager.Model prepare(ClientRailModelManager.Model original, NativeCrossoverLayout.Kind kind) {
        var parts = original.parts();
        var layout = NativeCrossoverLayout.example(kind);
        var output = new RailMeshAccumulator(layout.origin());
        try (var fixed = new NativeCrossoverMeshes(layout, original)) {
            NativeCrossoverMeshes.appendData(output, layout.origin(), fixed.buildWhole());
            for (var core : fixed.switches().values()) {
                var prepared = NativeTurnoutMeshes.prepare(core, fixed.sources());
                try { NativeCrossoverMeshes.appendData(output, layout.origin(), NativeTurnoutMeshes.build(core, prepared, null, true, 0)); }
                finally { NativeTurnoutMeshes.release(prepared); }
            }
        }
        return NativeTurnoutModels.preview(output.finish(), parts, original.padding());
    }
}
