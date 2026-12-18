/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.renderer;

import com.unrealtrainmod.client.renderer.hiz.VehicleHiZPotential;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import com.unrealtrainmod.client.compat.iris.IrisCompat;
import com.unrealtrainmod.client.compat.iris.IrisModelRenderer;
import com.unrealtrainmod.client.model.LoadedModel;
import com.unrealtrainmod.client.model.LoadedModel.Detail;
import com.unrealtrainmod.client.model.TextureLoader;
import com.unrealtrainmod.client.model.VehicleLod;
import com.unrealtrainmod.client.model.VehicleScriptLod;
import java.util.Map;
import java.util.function.Predicate;
import com.unrealtrainmod.client.renderer.instancing.InstancingStats;
import com.unrealtrainmod.client.renderer.instancing.VehiclePartCulling;
import com.unrealtrainmod.compat.rtm.script.VehicleScriptManager;
import com.unrealtrainmod.entity.TrainEntity;
import com.unrealtrainmod.vehicle.VehicleCatalog;
import com.unrealtrainmod.vehicle.VehiclePartRole;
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
    private static final SurfaceLighting RTM_INTERIOR_FILL = new SurfaceLighting(0, 1);

    private TrainModelRenderer() {}

    public static InstancingStats worldStatistics() { return WORLD.statistics(); }
    public static void resetWorldQueue() {
        clearWorld();
        WORLD.releaseVehicleBuffers();
        WORLD.resetStatistics();
    }

    /** Running or placed world vehicle: each source owns its part transform, then a script or the static geometry. */
    public static void render(LoadedModel model, VehiclePose vehiclePose, TrainEntity entity, float partialTick,
                              PoseStack pose, int light, Detail detail) {
        if (!model.livery().ready()) return;
        submitWorld(WORLD, model, vehiclePose, entity, partialTick, pose, light, detail, ShadowLevel.SHARED,
                TrainModelRenderer::submitNativePart, instance -> !instance.model().resident(), Map.of());
    }

    public enum PartStatus { DRAWN, PENDING, LIGHT_PENDING, FAILED }
    public enum ShadowLevel { SHARED, REDUCED, DEDICATED }

    @FunctionalInterface
    public interface PartSubmission {
        PartStatus submit(LoadedModel.Instance instance, Detail detail, VehicleLod.Result reduced, Runnable draw);
    }

    /** Reuses the entity's distance band while resolving readiness and fallback for each part. */
    public static Detail submitWorld(ModelDrawSink queue, LoadedModel model, VehiclePose vehiclePose, TrainEntity entity,
                                     float partialTick, PoseStack pose, int light, Detail requested, ShadowLevel shadow,
                                     PartSubmission submitter, Predicate<LoadedModel.Instance> waitForReduced,
                                     Map<LoadedModel.Instance, Detail> previousParts) {
        var stats = queue.statistics();
        long start = stats == null ? 0L : System.nanoTime();
        int previousLights = queue.lights();
        int lights = entity == null ? 0 : entity.lights();
        queue.lights(lights);
        Detail highest = null;
        boolean forceFull = entity == null || forceFullDetail(entity);
        boolean independentShadow = shadow != ShadowLevel.SHARED;
        var definition = entity == null ? null : VehicleCatalog.find(entity.getModelId());
        var controls = definition == null ? null : definition.rtmControls();
        int bodyLight = controls != null && controls.interiorLights() && entity.rtmInteriorLight() != 0
                ? RTM_INTERIOR_FILL.light(light) : light;
        boolean customButtons = !independentShadow && controls != null && !controls.buttons().isEmpty();
        boolean showLamps = !independentShadow && lights != 0 && controls != null && !controls.forwardLights().isEmpty();
        var previousLivery = queue.livery();
        queue.livery(model.livery());
        try {
            for (var instance : model.instances()) {
                long poseStart = stats == null ? 0L : System.nanoTime();
                pose.pushPose();
                try {
                    transformInstance(instance, vehiclePose, pose);
                    if (stats != null) stats.addPose(System.nanoTime() - poseStart);
                    boolean body = instance.definition().role() == VehiclePartRole.BODY;
                    int partLight = body ? bodyLight : light;
                    boolean liveScript = customButtons && instance.hasRenderScript();
                    boolean full = forceFull || liveScript;
                    var previous = instance.irBinding() == null ? previousParts.get(instance) : null;
                    var actual = submitWorldPart(queue, model, instance, vehiclePose, entity, partialTick, pose, partLight,
                            full ? Detail.FULL : requested, full, shadow == ShadowLevel.DEDICATED,
                            submitter, waitForReduced, previous);
                    if (actual == null) continue;
                    if (highest == null || actual.ordinal() > highest.ordinal()) highest = actual;
                    if (body && showLamps) {
                        var lamps = entity.runtimeState().reverser() < 0 ? controls.reverseLights() : controls.forwardLights();
                        for (var lamp : lamps) {
                            if ((lights & lamp.switchBit()) != 0)
                                queue.submitFlare(lamp.flare(), TextureLoader.RTM_FLARE, pose.last(), lamp.color(), 1);
                        }
                    }
                } finally {
                    pose.popPose();
                }
            }
        } finally {
            queue.livery(previousLivery);
            queue.lights(previousLights);
            if (stats != null) {
                if (highest != null && highest != Detail.FULL) stats.rigidVehicle(highest == Detail.REDUCED);
                stats.addSubmission(System.nanoTime() - start);
            }
        }
        return highest;
    }

    private static Detail submitWorldPart(ModelDrawSink queue, LoadedModel model, LoadedModel.Instance instance,
                                          VehiclePose vehiclePose, TrainEntity entity, float partialTick, PoseStack pose,
                                          int light, Detail requested, boolean forceFull, boolean dedicatedShadow, PartSubmission submitter,
                                          Predicate<LoadedModel.Instance> waitForReduced, Detail previous) {
        var script = instance.scriptLod();
        boolean rigid = !instance.hasRenderScript() || script != null && script.captured();
        boolean preferReduced = false;
        if (requested != Detail.FULL) {
            if (script != null) rigid = script.request();
            boolean coldReduction = false;
            boolean holdFull = false;
            if (rigid && requested == Detail.REDUCED) {
                var lod = instance.lod();
                lod.requestReduction();
                if (dedicatedShadow) {
                    var shadow = lod.requestShadow();
                    if (shadow != null && submitter.submit(instance, Detail.REDUCED, shadow,
                            () -> submitRigidPart(queue, model, instance, vehiclePose, entity, partialTick, pose, light, script, shadow))
                            == PartStatus.DRAWN) return Detail.REDUCED;
                }
                var reduced = lod.result();
                var status = reduced == null ? PartStatus.PENDING : submitter.submit(instance, Detail.REDUCED, reduced,
                        () -> submitRigidPart(queue, model, instance, vehiclePose, entity, partialTick, pose, light, script, reduced));
                if (status == PartStatus.DRAWN) return Detail.REDUCED;
                holdFull = status == PartStatus.LIGHT_PENDING && previous == Detail.FULL;
                coldReduction = status == PartStatus.PENDING && !lod.unavailable()
                        && (script == null || script.usesE353Ranges()) && waitForReduced.test(instance);
                if (coldReduction && !lod.reductionDelayed()) return null;
            }
            if (rigid && !holdFull) {
                var status = submitter.submit(instance, Detail.RIGID, null,
                        () -> submitRigidPart(queue, model, instance, vehiclePose, entity, partialTick, pose, light, script, null));
                if (status == PartStatus.DRAWN) return Detail.RIGID;
                preferReduced = previous == Detail.REDUCED && requested == Detail.RIGID && status != PartStatus.FAILED;
                // The cold fallback only needs the rigid part, not a third set of full-detail commands.
                if (coldReduction && status == PartStatus.PENDING) return null;
            }
        }
        // On approach prefer the last complete part over a third, cold detail level.
        if (preferReduced && submitExistingReduced(queue, model, instance, vehiclePose, entity, partialTick, pose, light, submitter))
            return Detail.REDUCED;
        if (VehicleScriptManager.ready(instance) && submitter.submit(instance, Detail.FULL, null,
                () -> submitFullPart(queue, model, instance, vehiclePose, entity, partialTick, pose, light)) == PartStatus.DRAWN)
            return Detail.FULL;
        if (!forceFull && rigid && requested == Detail.FULL && previous == Detail.RIGID
                && submitter.submit(instance, Detail.RIGID, null,
                () -> submitRigidPart(queue, model, instance, vehiclePose, entity, partialTick, pose, light, script, null))
                == PartStatus.DRAWN) return Detail.RIGID;
        if (!forceFull && rigid && requested != Detail.REDUCED && !preferReduced
                && submitExistingReduced(queue, model, instance, vehiclePose, entity, partialTick, pose, light, submitter))
            return Detail.REDUCED;
        return null;
    }

    private static boolean submitExistingReduced(ModelDrawSink queue, LoadedModel model, LoadedModel.Instance instance,
                                                 VehiclePose vehiclePose, TrainEntity entity, float partialTick,
                                                 PoseStack pose, int light, PartSubmission submitter) {
        var reduced = instance.lod().result();
        return reduced != null && submitter.submit(instance, Detail.REDUCED, reduced,
                () -> submitRigidPart(queue, model, instance, vehiclePose, entity, partialTick, pose, light,
                        instance.scriptLod(), reduced)) == PartStatus.DRAWN;
    }

    private static PartStatus submitNativePart(LoadedModel.Instance instance, Detail detail, VehicleLod.Result reduced, Runnable draw) {
        var geometry = instance.model();
        var script = instance.scriptLod();
        boolean ready;
        boolean failed;
        if (reduced != null) {
            ready = reduced.nativeReady();
            if (script != null) ready &= script.pantographNativeReady();
            failed = reduced.uploadFailed() || script != null && script.pantographNativeFailed();
        } else {
            boolean sourceNeeded = detail == Detail.FULL || script == null || !script.usesE353Ranges();
            ready = !sourceNeeded || (geometry.texturesReady() & geometry.nativeReady());
            if (detail == Detail.RIGID && script != null) ready &= script.nativeReady();
            failed = sourceNeeded && geometry.texturesFailed()
                    || detail == Detail.RIGID && script != null && script.nativeFailed();
        }
        if (failed) return PartStatus.FAILED;
        if (!ready) return PartStatus.PENDING;
        int first = WORLD.partStart();
        draw.run();
        if (first >= 0) WORLD.finishPart(first, instance, detail);
        return PartStatus.DRAWN;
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
        if (queue instanceof ModelRenderQueue && !worldReady(model)) return;
        submitReady(queue, model, vehiclePose, entity, partialTick, pose, light);
    }

    private static void submitReady(ModelDrawSink queue, LoadedModel model, VehiclePose vehiclePose,
                                    TrainEntity entity, float partialTick, PoseStack pose, int light) {
        var stats = queue.statistics();
        long submitStart = stats == null ? 0L : System.nanoTime();
        int previousLights = queue.lights();
        var previousLivery = queue.livery();
        queue.livery(model.livery());
        queue.lights(entity == null ? 0 : entity.lights());
        try {
            for (var instance : model.instances()) {
                long poseStart = stats == null ? 0L : System.nanoTime();
                pose.pushPose();
                try {
                    transformInstance(instance, vehiclePose, pose);
                    if (stats != null) stats.addPose(System.nanoTime() - poseStart);
                    submitFullPart(queue, model, instance, vehiclePose, entity, partialTick, pose, light);
                } finally {
                    pose.popPose();
                }
            }
        } finally {
            queue.livery(previousLivery);
            queue.lights(previousLights);
            if (stats != null) stats.addSubmission(System.nanoTime() - submitStart);
        }
    }

    @SuppressWarnings("null") // A nonzero script timestamp requires a statistics collector.
    private static void submitFullPart(ModelDrawSink queue, LoadedModel model, LoadedModel.Instance instance,
                                       VehiclePose vehiclePose, TrainEntity entity, float partialTick,
                                       PoseStack pose, int light) {
        var stats = queue.statistics();
        if (instance.definition().source().format() == ModelSource.Format.IR_OBJ) {
            var irFrame = IrModelRenderer.sample(model, entity, vehiclePose, partialTick);
            if (stats != null) stats.irSelection(instance.visibleParts(), false, queue.lights());
            queue.submitGeometry(instance.model(), instance.visibleParts(), pose, light);
            IrModelRenderer.submit(queue, instance, irFrame, pose, light);
            return;
        }
        long scriptStart = stats != null && instance.hasRenderScript() ? System.nanoTime() : 0L;
        boolean scripted;
        try {
            scripted = VehicleScriptManager.render(queue, entity, vehiclePose, instance, pose, light, partialTick);
        } finally {
            if (scriptStart != 0L) stats.addScript(System.nanoTime() - scriptStart);
        }
        if (!scripted) queue.submitGeometry(instance.model(), instance.visibleParts(), pose, light);
        VehicleActionRenderer.submit(queue, instance, entity, partialTick, pose, light, scripted);
        submitRollsign(queue, instance, instance.model(), entity, pose, light);
    }

    private static void submitRigidPart(ModelDrawSink queue, LoadedModel model, LoadedModel.Instance instance,
                                        VehiclePose vehiclePose, TrainEntity entity, float partialTick, PoseStack pose,
                                        int light, VehicleScriptLod script, VehicleLod.Result reduced) {
        var geometry = instance.model();
        var rigidIrParts = instance.rigidIrParts();
        boolean hasDistantIrParts = !instance.distantIrParts().isEmpty();
        var irFrame = !rigidIrParts.isEmpty() || hasDistantIrParts
                ? IrModelRenderer.sampleDistant(model, entity, vehiclePose, partialTick) : null;
        if (reduced != null) {
            reduced.submit(queue, pose, light, irFrame);
            if (!reduced.dedicatedShadow())
                submitRollsign(queue, instance, reduced.originalGeometry(queue, geometry), entity, pose, light);
        } else {
            if (script != null) script.submit(queue, pose, light);
            else if (rigidIrParts.isEmpty()) queue.submitGeometry(geometry, instance.rigidParts(), pose, light);
            else IrModelRenderer.submitLod1(queue, instance, rigidIrParts, irFrame, pose.last(), light);
            submitRollsign(queue, instance, script == null ? geometry : script.rollsignGeometry(queue), entity, pose, light);
        }
        if (hasDistantIrParts) IrModelRenderer.submitDistant(queue, instance, irFrame, pose, light, reduced);
        if (script == null) VehicleActionRenderer.submitPantographs(queue, instance, entity, partialTick, pose, light, reduced);
        else if (script.hasPantograph()) script.submitPantograph(queue, pose, light, entity.pantographStep(partialTick));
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

    public static boolean ready(LoadedModel model) {
        // Both preview paths request the bound textures after script, pose and light selection.
        boolean ready = VehicleScriptManager.ready(model);
        if (!ModelRenderQueue.irisPreview()) {
            for (var instance : model.instances()) ready &= instance.model().previewReady();
        }
        return ready;
    }

    private static boolean worldReady(LoadedModel model) {
        boolean ready = VehicleScriptManager.ready(model);
        ready &= model.livery().ready();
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
        if (IrisCompat.active())
            return IrisModelRenderer.renderPart(instance, name, pose, buffers, light);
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
        IrisModelRenderer.beginFrame();
    }

    public static void onRenderStage(RenderLevelStageEvent event) {
        if (IrisCompat.active()) return;
        var stage = event.getStage();
        if (stage == RenderLevelStageEvent.Stage.AFTER_SKY || stage == RenderLevelStageEvent.Stage.AFTER_LEVEL) {
            clearWorld();
        } else if (stage == RenderLevelStageEvent.Stage.AFTER_ENTITIES) {
            try { WORLD.drawOpaque(); }
            finally { VehicleHiZPotential.endView(); }
            var stats = WORLD.statistics();
            if (stats != null) VehiclePartCulling.nativeSubmitted(stats.opaqueGpuCalls());
        } else if (stage == RenderLevelStageEvent.Stage.AFTER_PARTICLES) {
            // Keep the event's active target, including the fabulous particles target.
            WORLD.drawTranslucent();
        }
    }

    public static void clearWorld() { WORLD.clear(); VehicleFlareRenderer.clear(); }
    public static void closeWorld() {
        com.unrealtrainmod.client.ClientModelManager.INSTANCE.releaseGpu();
        com.unrealtrainmod.client.texture.MaterialTexture.cancelPending();
        com.unrealtrainmod.client.compat.iris.IrisMaterials.clear();
        WORLD.close();
        IrModelRenderer.clear();
        IrisModelRenderer.clear();
        com.unrealtrainmod.client.texture.MaterialTexture.releasePbr();
    }

    public static void onLevelUnload(LevelEvent.Unload event) {
        if (event.getLevel() instanceof ClientLevel) closeWorld();
    }

    public static void onLogout(ClientPlayerNetworkEvent.LoggingOut event) { closeWorld(); }
}
