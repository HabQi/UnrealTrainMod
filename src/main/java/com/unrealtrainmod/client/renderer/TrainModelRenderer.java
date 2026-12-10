/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.renderer;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import com.unrealtrainmod.client.model.LoadedModel;
import com.unrealtrainmod.client.model.LoadedModel.Detail;
import com.unrealtrainmod.client.model.LoadedModel.Reduction;
import com.unrealtrainmod.client.renderer.instancing.InstancingStats;
import com.unrealtrainmod.compat.rtm.script.VehicleScriptManager;
import com.unrealtrainmod.entity.TrainEntity;
import com.unrealtrainmod.vehicle.VehiclePose;
import com.unrealtrainmod.model.ModelSource;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.multiplayer.ClientLevel;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.RenderFrameEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.event.level.LevelEvent;

/** World submissions are deferred so all visible trains share the same opaque and translucent stages. */
public final class TrainModelRenderer {
    private static final ModelRenderQueue WORLD = new ModelRenderQueue();
    private static final SurfaceLighting ROLLSIGN_FULL_BRIGHT = new SurfaceLighting(1, 0);

    private TrainModelRenderer() {}

    public static InstancingStats worldStatistics() { return WORLD.statistics(); }
    public static void resetStatistics() { WORLD.resetStatistics(); }

    /** Running or placed world vehicle: each source owns its part transform, then a script or the static geometry. */
    public static void render(LoadedModel model, VehiclePose vehiclePose, TrainEntity entity, float partialTick,
                              PoseStack pose, int light, Detail detail) {
        if (detail == Detail.REDUCED) {
            var reduction = model.requestReduction();
            if (reduction == Reduction.READY && reducedReady(model)) {
                submitRigid(WORLD, model, vehiclePose, entity, partialTick, pose, light, Detail.REDUCED);
                return;
            }
            boolean uploadFailed = reduction == Reduction.READY
                    && model.instances().stream().anyMatch(instance -> instance.lod().result().uploadFailed()
                    || instance.scriptLod() != null && instance.scriptLod().pantographNativeFailed());
            if ((!model.hasRenderScripts() || model.hasE353Pantograph()) && reduction != Reduction.UNAVAILABLE && !uploadFailed
                    && !sourceResident(model)) return;
            detail = Detail.RIGID;
        }
        if (detail == Detail.RIGID) {
            if (!model.hasRenderScripts()) {
                if (ready(model)) submitRigid(WORLD, model, vehiclePose, entity, partialTick, pose, light, Detail.RIGID);
                else if (model.reduction() == Reduction.READY && reducedReady(model))
                    submitRigid(WORLD, model, vehiclePose, entity, partialTick, pose, light, Detail.REDUCED);
                return;
            }
            if (model.requestScriptRigid() && scriptRigidNativeReady(model)) {
                submitRigid(WORLD, model, vehiclePose, entity, partialTick, pose, light, Detail.RIGID);
                return;
            }
            if (model.hasE353Pantograph() && !sourceResident(model) && !scriptRigidNativeFailed(model)) {
                if (model.reduction() == Reduction.READY && reducedReady(model))
                    submitRigid(WORLD, model, vehiclePose, entity, partialTick, pose, light, Detail.REDUCED);
                return;
            }
        }
        if (ready(model)) submitReady(WORLD, model, vehiclePose, entity, partialTick, pose, light);
        else if (!forceFullDetail(entity) && model.reduction() == Reduction.READY
                && model.instances().stream().allMatch(instance -> instance.lod().result().nativeResident())
                && reducedReady(model)) {
            submitRigid(WORLD, model, vehiclePose, entity, partialTick, pose, light, Detail.REDUCED);
        }
    }

    public static boolean forceFullDetail(TrainEntity entity) {
        var minecraft = Minecraft.getInstance();
        return minecraft.gameRenderer.getMainCamera().getEntity() == entity
                || minecraft.player != null && minecraft.player.getVehicle() == entity;
    }

    /** Static display model with no entity and no rail pose; scripts run in the entity-less preview context. */
    public static void renderPlaced(LoadedModel model, PoseStack pose, int light) {
        submit(WORLD, model, null, null, 0.0f, pose, light);
    }

    /** Submits a ready model to the preview or thumbnail scene. */
    public static void submitPreview(ModelRenderQueue queue, LoadedModel model, PoseStack pose, int light) {
        submitReady(queue, model, null, null, 0.0f, pose, light);
    }

    public static void submit(ModelDrawSink queue, LoadedModel model, VehiclePose vehiclePose,
                               TrainEntity entity, float partialTick, PoseStack pose, int light) {
        if (queue instanceof ModelRenderQueue && !ready(model)) return;
        submitReady(queue, model, vehiclePose, entity, partialTick, pose, light);
    }

    @SuppressWarnings("null") // A nonzero script timestamp requires a statistics collector.
    private static void submitReady(ModelDrawSink queue, LoadedModel model, VehiclePose vehiclePose,
                                    TrainEntity entity, float partialTick, PoseStack pose, int light) {
        var stats = queue.statistics();
        long submitStart = stats == null ? 0L : System.nanoTime();
        int previousLights = queue.lights();
        queue.lights(entity == null ? 0 : entity.lights());
        try {
            var irFrame = model.instances().stream().anyMatch(instance -> instance.definition().source().format() == ModelSource.Format.IR_OBJ)
                    ? IrModelRenderer.sample(model, entity, vehiclePose, partialTick) : null;
            for (var instance : model.instances()) {
                long poseStart = stats == null ? 0L : System.nanoTime();
                pose.pushPose();
                try {
                    transformInstance(instance, vehiclePose, pose);
                    if (stats != null) stats.addPose(System.nanoTime() - poseStart);
                    if (instance.definition().source().format() == ModelSource.Format.IR_OBJ) {
                        if (stats != null) stats.irSelection(instance.visibleParts(), false, queue.lights());
                        queue.submitGeometry(instance.model(), instance.visibleParts(), pose, light);
                        IrModelRenderer.submit(queue, instance, irFrame, pose, light);
                        continue;
                    }
                    long scriptStart = stats != null && instance.definition().source().rendererPath() != null ? System.nanoTime() : 0L;
                    boolean scripted;
                    try {
                        scripted = VehicleScriptManager.render(queue, entity, vehiclePose, instance, pose, light, partialTick);
                    } finally {
                        if (scriptStart != 0L) stats.addScript(System.nanoTime() - scriptStart);
                    }
                    if (!scripted) {
                        // The caller already applied the instance offset, so submit source-local geometry directly.
                        queue.submitGeometry(instance.model(), instance.visibleParts(), pose, light);
                        VehicleActionRenderer.submit(queue, instance, entity, partialTick, pose, light, false);
                    } else {
                        // A working body script owns every body part, including any part named by a door action.
                        VehicleActionRenderer.submit(queue, instance, entity, partialTick, pose, light, true);
                    }
                    submitRollsign(queue, instance, instance.model(), entity, pose, light);
                } finally {
                    pose.popPose();
                }
            }
        } finally {
            queue.lights(previousLights);
            if (stats != null) stats.addSubmission(System.nanoTime() - submitStart);
        }
    }

    public static void submitRigid(ModelDrawSink queue, LoadedModel model, VehiclePose vehiclePose,
                                   TrainEntity entity, float partialTick, PoseStack pose, int light, Detail detail) {
        var stats = queue.statistics();
        long start = stats == null ? 0L : System.nanoTime();
        int previousLights = queue.lights();
        queue.lights(entity.lights());
        try {
            IrModelRenderer.Frame irFrame = null;
            for (var instance : model.instances()) {
                long poseStart = stats == null ? 0L : System.nanoTime();
                pose.pushPose();
                try {
                    transformInstance(instance, vehiclePose, pose);
                    if (stats != null) stats.addPose(System.nanoTime() - poseStart);
                    var reduced = detail == Detail.REDUCED ? instance.lod().result() : null;
                    var geometry = instance.model();
                    var scripted = instance.scriptLod();
                    var rigidIrParts = instance.rigidIrParts();
                    boolean hasDistantIrParts = !instance.distantIrParts().isEmpty();
                    if (irFrame == null && (!rigidIrParts.isEmpty() || hasDistantIrParts)) {
                        irFrame = IrModelRenderer.sampleDistant(model, entity, vehiclePose, partialTick);
                    }
                    if (reduced != null) {
                        reduced.submit(queue, pose, light, irFrame);
                        submitRollsign(queue, instance, reduced.originalGeometry(queue, geometry), entity, pose, light);
                    } else {
                        if (scripted != null) scripted.submit(queue, pose, light);
                        else if (rigidIrParts.isEmpty()) queue.submitGeometry(geometry, instance.rigidParts(), pose, light);
                        else IrModelRenderer.submitLod1(queue, instance, rigidIrParts, irFrame, pose.last(), light);
                        submitRollsign(queue, instance, scripted == null ? geometry : scripted.rollsignGeometry(queue), entity, pose, light);
                    }
                    if (hasDistantIrParts) {
                        IrModelRenderer.submitDistant(queue, instance, irFrame, pose, light, reduced);
                    }
                    if (scripted != null && scripted.hasPantograph()) {
                        scripted.submitPantograph(queue, pose, light, entity.pantographStep(partialTick));
                    }
                } finally {
                    pose.popPose();
                }
            }
        } finally {
            queue.lights(previousLights);
            if (stats != null) {
                stats.rigidVehicle(detail == Detail.REDUCED);
                stats.addSubmission(System.nanoTime() - start);
            }
        }
    }

    private static void submitRollsign(ModelDrawSink queue, LoadedModel.Instance instance, LoadedModel.Geometry geometry,
                                       TrainEntity entity, PoseStack pose, int light) {
        var rollsigns = instance.rollsigns();
        if (rollsigns.isEmpty()) return;
        int index = entity == null ? 0 : entity.rollsignIndex();
        var frame = rollsigns.get(index >= 0 && index < rollsigns.size() ? index : 0);
        queue.submitGeometry(geometry, frame.lit(), pose, light);
        queue.submitGeometry(geometry, frame.fullBright(), pose.last(), light, false, ROLLSIGN_FULL_BRIGHT);
    }

    private static boolean reducedReady(LoadedModel model) {
        boolean ready = true;
        for (var instance : model.instances()) {
            ready &= instance.lod().result().nativeReady();
            var script = instance.scriptLod();
            if (script != null) ready &= script.pantographNativeReady();
        }
        return ready;
    }

    private static boolean scriptRigidNativeReady(LoadedModel model) {
        boolean ready = true;
        for (var instance : model.instances()) {
            var script = instance.scriptLod();
            if (script == null || !script.usesE353Ranges()) {
                ready &= instance.model().texturesReady();
                ready &= instance.model().nativeReady();
            }
            if (script != null) ready &= script.nativeReady();
        }
        return ready;
    }

    private static boolean sourceResident(LoadedModel model) {
        return model.instances().stream().allMatch(instance -> instance.model().resident());
    }

    private static boolean scriptRigidNativeFailed(LoadedModel model) {
        for (var instance : model.instances()) {
            var script = instance.scriptLod();
            if (script != null && script.nativeFailed()) return true;
        }
        return false;
    }

    public static boolean ready(LoadedModel model) {
        boolean ready = VehicleScriptManager.ready(model);
        for (var instance : model.instances()) {
            ready &= instance.model().texturesReady();
            ready &= instance.model().nativeReady();
        }
        return ready;
    }

    /** Rendering and model picking use the same source-local instance frame. */
    public static void transformInstance(LoadedModel.Instance instance, VehiclePose vehiclePose, PoseStack pose) {
        if (vehiclePose != null) {
            var transform = vehiclePose.partTransform(instance.definition());
            var p = transform.position();
            pose.translate(p.x(), p.y(), p.z());
            pose.mulPose(transform.rotation());
        } else {
            var offset = instance.offset();
            pose.translate(offset.x(), offset.y(), offset.z());
            if (instance.definition().reversedBogie()) pose.mulPose(Axis.YP.rotationDegrees(180));
        }
    }

    /** Exact-name matches include hidden parts; submission never changes source visibility or geometry. */
    public static boolean renderPart(LoadedModel.Instance instance, String name, PoseStack pose,
                                     MultiBufferSource buffers, int light) {
        if (com.unrealtrainmod.client.compat.iris.IrisCompat.active())
            return com.unrealtrainmod.client.compat.iris.IrisModelRenderer.renderPart(instance, name, pose, buffers, light);
        return submitPart(WORLD, instance, name, pose, light);
    }

    /** Independent scenes can use named-part selections without leaking into the world queue. */
    public static boolean submitPart(ModelRenderQueue queue, LoadedModel.Instance instance,
                                     String name, PoseStack pose, int light) {
        var selection = instance.model().partsByName().get(name);
        if (selection == null) return false;
        if (!instance.model().texturesReady() | !instance.model().nativeReady()) return true;
        queue.submit(instance, selection, pose, light);
        return true;
    }

    public static void onFramePre(RenderFrameEvent.Pre event) {
        clearWorld();
        IrModelRenderer.beginFrame();
        com.unrealtrainmod.client.compat.iris.IrisModelRenderer.beginFrame();
    }

    public static void onRenderStage(RenderLevelStageEvent event) {
        if (com.unrealtrainmod.client.compat.iris.IrisCompat.active()) return;
        var stage = event.getStage();
        if (stage == RenderLevelStageEvent.Stage.AFTER_SKY || stage == RenderLevelStageEvent.Stage.AFTER_LEVEL) {
            clearWorld();
        } else if (stage == RenderLevelStageEvent.Stage.AFTER_ENTITIES) {
            WORLD.drawOpaque();
        } else if (stage == RenderLevelStageEvent.Stage.AFTER_PARTICLES) {
            // Keep the event's active target, including the fabulous particles target.
            WORLD.drawTranslucent();
            IrFlareRenderer.draw();
        }
    }

    public static void clearWorld() { WORLD.clear(); IrFlareRenderer.clear(); }
    public static void closeWorld() {
        com.unrealtrainmod.client.ClientModelManager.INSTANCE.releaseGpu();
        com.unrealtrainmod.client.texture.MaterialTexture.cancelPending();
        com.unrealtrainmod.client.compat.iris.IrisMaterials.clear();
        WORLD.close();
        IrFlareRenderer.release();
        IrModelRenderer.clear();
        com.unrealtrainmod.client.compat.iris.IrisModelRenderer.clear();
        com.unrealtrainmod.client.texture.MaterialTexture.releasePbr();
    }

    public static void onLevelUnload(LevelEvent.Unload event) {
        if (event.getLevel() instanceof ClientLevel) closeWorld();
    }

    public static void onLogout(ClientPlayerNetworkEvent.LoggingOut event) { closeWorld(); }
}
