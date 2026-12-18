/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.renderer;

import com.mojang.blaze3d.vertex.PoseStack;
import com.unrealtrainmod.client.model.LoadedModel;
import com.unrealtrainmod.client.model.VehicleLod;
import com.unrealtrainmod.compat.rtm.script.ScriptDiagnostics;
import com.unrealtrainmod.entity.TrainEntity;
import com.unrealtrainmod.vehicle.VehicleAction;
import com.unrealtrainmod.vehicle.VehicleDoor;
import com.unrealtrainmod.vehicle.VehiclePartRole;
import org.joml.Quaternionf;

/**
 * Draws configured doors and pantographs. Progress comes from the vehicle
 * instance, while the action definition and part selections are shared by the model source.
 */
public final class VehicleActionRenderer {
    private VehicleActionRenderer() {}

    /**
     * @param scriptOwnsBody the body renderer took over this model instance and already drew the moving objects,
     *                       so the configured actions must not submit them a second time
     */
    public static void submit(ModelDrawSink queue, LoadedModel.Instance instance, TrainEntity entity,
                              float partialTick, PoseStack pose, int light, boolean scriptOwnsBody) {
        var definition = instance.definition();
        if (definition.role() != VehiclePartRole.BODY) return;
        var actions = definition.actions();
        if (actions.isEmpty()) return;
        if (scriptOwnsBody) {
            ScriptDiagnostics.actionIgnoredForScript(definition.source().model().toString());
            return;
        }
        submitDoors(queue, instance, entity, VehicleDoor.LEFT, partialTick, pose, light);
        submitDoors(queue, instance, entity, VehicleDoor.RIGHT, partialTick, pose, light);
        submitPantographs(queue, instance, entity, partialTick, pose, light, null);
    }

    static void submitPantographs(ModelDrawSink queue, LoadedModel.Instance instance, TrainEntity entity,
                                   float partialTick, PoseStack pose, int light, VehicleLod.Result reduced) {
        var actions = instance.definition().actions().pantographs();
        if (actions.isEmpty()) return;
        // RTM authors the mesh raised. The configured transforms fold it down to the rest pose.
        float fold = entity == null ? 1 : 1 - entity.pantographMovement(partialTick);
        float move = sigmoid(fold);
        for (var action : actions) submitAction(queue, instance, action, move, pose, light, reduced);
    }

    private static void submitDoors(ModelDrawSink queue, LoadedModel.Instance instance, TrainEntity entity,
                                    VehicleDoor side, float partialTick, PoseStack pose, int light) {
        var actions = instance.definition().actions().doors(side);
        if (actions.isEmpty()) return;
        float move = entity == null ? 0 : sigmoid(entity.doorMovement(side, partialTick));
        for (var action : actions) submitAction(queue, instance, action, move, pose, light, null);
    }

    private static void submitAction(ModelDrawSink queue, LoadedModel.Instance instance, VehicleAction action,
                                     float move, PoseStack pose, int light, VehicleLod.Result reduced) {
        var source = instance.model();
        var pivot = action.pivot();
        pose.pushPose();
        try {
            pose.translate(pivot.x(), pivot.y(), pivot.z());
            for (var transform : action.transforms()) {
                if (transform instanceof VehicleAction.Translate value) {
                    pose.translate(value.x() * move, value.y() * move, value.z() * move);
                } else if (transform instanceof VehicleAction.Rotate value) {
                    rotate(pose, value.angle() * move, value.x(), value.y(), value.z());
                }
            }
            pose.translate(-pivot.x(), -pivot.y(), -pivot.z());
            var prepared = source.actionSelections().get(action);
            if (!prepared.selection().batches().isEmpty()) {
                if (reduced == null) queue.submitGeometry(source, prepared.selection(), pose, light);
                else reduced.submitOriginal(queue, source, prepared.selection(), pose.last(), light, SurfaceLighting.NONE);
            }
            for (String name : prepared.missingNames())
                ScriptDiagnostics.missingActionPart(instance.definition().source().model().toString(), name);
            // Child actions inherit the parent pivot and movement, matching the legacy renderer.
            for (var child : action.children()) submitAction(queue, instance, child, move, pose, light, reduced);
        } finally {
            pose.popPose();
        }
    }

    /** RTM applies one eased progress value to the root node and all of its children. */
    static float sigmoid(float progress) {
        if (progress <= 0.0f) return 0.0f;
        if (progress >= 1.0f) return 1.0f;
        float scaled = (progress - 0.5f) * 5.0f;
        float curve = (float)((double)scaled / Math.sqrt(1.0 + (double)scaled * scaled));
        return (curve + 1.0f) * 0.5f;
    }

    private static void rotate(PoseStack pose, float angle, float x, float y, float z) {
        float scale = (float)(1.0 / Math.sqrt((double)x * x + (double)y * y + (double)z * z));
        pose.mulPose(new Quaternionf().rotateAxis((float)Math.toRadians(angle), x * scale, y * scale, z * scale));
    }
}
