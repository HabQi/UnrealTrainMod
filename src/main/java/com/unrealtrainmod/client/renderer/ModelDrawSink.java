/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.renderer;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import com.unrealtrainmod.client.model.LoadedModel;
import com.unrealtrainmod.client.model.VehicleLivery;
import com.unrealtrainmod.client.model.PartSelection;
import com.unrealtrainmod.client.renderer.instancing.InstancingStats;
import com.unrealtrainmod.compat.ir.IrLightingDefinition;
import net.minecraft.resources.ResourceLocation;

/** Model commands are independent of the view and the eventual drawing backend. */
public interface ModelDrawSink {
    boolean worldView();
    int lights();
    void lights(int value);
    VehicleLivery livery();
    void livery(VehicleLivery value);

    void submitGeometry(LoadedModel.Geometry source, PartSelection selection, PoseStack.Pose pose,
                        int light, boolean directionalLighting);

    void submitGeometry(LoadedModel.Geometry source, PartSelection selection, PoseStack.Pose pose,
                        int light, boolean directionalLighting, SurfaceLighting lighting);

    void submitFlare(IrLightingDefinition.Flare flare,
                     ResourceLocation texture, PoseStack.Pose pose, int color, float strength);

    default InstancingStats statistics() { return null; }

    default void submitGeometry(LoadedModel.Geometry source, PartSelection selection, PoseStack pose, int light) {
        submitGeometry(source, selection, pose.last(), light, true);
    }

    default void submit(LoadedModel.Instance instance, PartSelection selection, PoseStack pose, int light) {
        pose.pushPose();
        try {
            var offset = instance.offset();
            pose.translate(offset.x(), offset.y(), offset.z());
            if (instance.definition().reversedBogie()) pose.mulPose(Axis.YP.rotationDegrees(180));
            submitGeometry(instance.model(), selection, pose, light);
        } finally {
            pose.popPose();
        }
    }
}
