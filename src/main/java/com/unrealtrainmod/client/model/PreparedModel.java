/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.model;

import com.unrealtrainmod.client.renderer.RenderBatch;
import com.unrealtrainmod.model.IndexedMesh;
import com.unrealtrainmod.vehicle.VehicleAction;
import com.unrealtrainmod.compat.ir.IrVehicleDefinition;
import com.unrealtrainmod.compat.rtm.RtmRollsign;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** CPU geometry and selections awaiting render-thread upload. */
public record PreparedModel(List<ModelPart> parts, PartSelection visibleParts,
                            Map<Set<String>, PartSelection> bodyParts,
                            Map<VehicleAction, ActionSelection> actionSelections, List<PartSelection> pantographParts,
                            Map<String, PartSelection> partsByName, Map<IrVehicleDefinition, IrModelBinding> irBindings,
                            Map<RtmRollsign, List<RollsignFrame>> rollsigns, List<RenderBatch> batches,
                            Map<IndexedMesh, List<OpaqueBatchMerger.TileRange>> tiles,
                            Map<RenderBatch, List<RenderBatch>> rigidLights, String packageDigest, boolean voxelLod,
                            VehicleScriptModel scriptModel) {
    public record RollsignFrame(PartSelection lit, PartSelection fullBright) {}
}
