/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.compat.iris;

import com.unrealtrainmod.client.GpuMemory;
import com.unrealtrainmod.client.ClientConfig;
import com.unrealtrainmod.client.GpuTimeSpan;
import com.unrealtrainmod.client.model.LoadedModel;
import com.unrealtrainmod.client.model.LoadedModel.Detail;
import com.unrealtrainmod.client.model.VehicleLod;
import com.unrealtrainmod.client.renderer.TrainModelRenderer.PartStatus;
import com.unrealtrainmod.client.renderer.TrainModelRenderer.ShadowLevel;
import com.unrealtrainmod.entity.TrainEntity;
import com.unrealtrainmod.vehicle.VehiclePartRole;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import net.minecraft.resources.ResourceLocation;
import org.slf4j.LoggerFactory;

/** Train geometry is counted after shadow selection, before adjacent ranges are merged. */
public final class IrisShadowStats {
    private static final org.slf4j.Logger LOGGER = LoggerFactory.getLogger("UnrealTrainMod/Iris");
    private static IrisShadowStats current;
    private final IrisShadowTimer timer = new IrisShadowTimer();
    private final boolean independentLod = GpuMemory.shadowLod();
    private final boolean shadow2 = GpuMemory.shadowLod2();
    private final Set<TrainEntity> main = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<TrainEntity> shadows = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<TrainEntity> simplified = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<ResourceLocation, Model> models = new HashMap<>();
    private long start = System.nanoTime();
    private int passes, frames, shadowVehicles, shadowOnly, shadowOnlySimplified;

    static final class Model {
        private final long[] lod = new long[Detail.values().length];
        private final long[] parts = new long[VehiclePartRole.values().length];
        private final long[] selected = new long[Detail.values().length];
        private long total, saved, beforeSubmission;
        private long dedicatedTriangles, dedicatedParts, savedVsLod2;
        private long dedicatedBogies, bogieSavedVsLod2;
        private long shadowPending, shadowUnavailable, shadowUploadPending, shadowUploadFailed;
        private String name;
        private long unsupportedScript, lodPending, lodUnavailable, uploadPending, uploadFailed;

        void triangles(LoadedModel.Instance part, Detail detail, boolean dedicated, int count) {
            if (name == null) name = part.modelName();
            total += count;
            if (dedicated) dedicatedTriangles += count;
            else lod[detail.ordinal()] += count;
            parts[part.definition().role().ordinal()] += count;
        }

        void attempt(LoadedModel.Instance part, Detail detail, VehicleLod.Result reduced, int lights, PartStatus status,
                     ShadowLevel level) {
            if (reduced != null && reduced.dedicatedShadow()) {
                if (status == PartStatus.DRAWN) {
                    dedicatedParts++;
                    saved += reduced.savedVsRigid(lights);
                    savedVsLod2 += reduced.savedVsLod2(lights);
                    if (part.definition().role() != VehiclePartRole.BODY) {
                        dedicatedBogies++;
                        bogieSavedVsLod2 += reduced.savedVsLod2(lights);
                    }
                } else if (status == PartStatus.PENDING) shadowUploadPending++;
                else if (status == PartStatus.FAILED) shadowUploadFailed++;
                return;
            }
            if (level == ShadowLevel.DEDICATED
                    && (detail == Detail.REDUCED || detail == Detail.RIGID && part.lod().result() == null)) {
                var lod = part.lod();
                if (lod.shadowUnavailable()) shadowUnavailable++;
                else if (lod.shadowPreparing()) shadowPending++;
            }
            if (status == PartStatus.DRAWN) {
                selected[detail.ordinal()]++;
                if (reduced != null) saved += reduced.savedVsRigid(lights);
            }
            if (detail == Detail.REDUCED) {
                if (status == PartStatus.PENDING) uploadPending++;
                if (status == PartStatus.FAILED) uploadFailed++;
            } else if (detail == Detail.RIGID) {
                var reduction = part.lod();
                if (reduction.unavailable()) lodUnavailable++;
                else if (reduction.result() == null) lodPending++;
            } else if (part.hasRenderScript()) {
                var script = part.scriptLod();
                if (script == null || script.unavailable()) unsupportedScript++;
                else if (!script.captured()) lodPending++;
            }
        }

        private void add(Model other) {
            for (int i = 0; i < lod.length; i++) lod[i] += other.lod[i];
            for (int i = 0; i < parts.length; i++) parts[i] += other.parts[i];
            total += other.total;
            saved += other.saved;
            dedicatedTriangles += other.dedicatedTriangles;
            dedicatedParts += other.dedicatedParts;
            savedVsLod2 += other.savedVsLod2;
            dedicatedBogies += other.dedicatedBogies;
            bogieSavedVsLod2 += other.bogieSavedVsLod2;
            shadowPending += other.shadowPending;
            shadowUnavailable += other.shadowUnavailable;
            shadowUploadPending += other.shadowUploadPending;
            shadowUploadFailed += other.shadowUploadFailed;
            for (int i = 0; i < selected.length; i++) selected[i] += other.selected[i];
            unsupportedScript += other.unsupportedScript;
            lodPending += other.lodPending;
            lodUnavailable += other.lodUnavailable;
            uploadPending += other.uploadPending;
            uploadFailed += other.uploadFailed;
        }

        private String breakdown() {
            return "triangles=" + total + " shadowTrianglesByLod[full/rigid/reduced/dedicated]="
                    + lod[Detail.FULL.ordinal()] + "/" + lod[Detail.RIGID.ordinal()] + "/" + lod[Detail.REDUCED.ordinal()]
                    + "/" + dedicatedTriangles
                    + " shadowPartTriangles[body/front/rear/additional]=" + parts[VehiclePartRole.BODY.ordinal()] + "/"
                    + parts[VehiclePartRole.FRONT_BOGIE.ordinal()] + "/" + parts[VehiclePartRole.REAR_BOGIE.ordinal()]
                    + "/" + parts[VehiclePartRole.ADDITIONAL_BOGIE.ordinal()]
                    + " independentParts[reduced/rigid/full/dedicated]=" + selected[Detail.REDUCED.ordinal()] + "/"
                    + selected[Detail.RIGID.ordinal()] + "/" + selected[Detail.FULL.ordinal()] + "/" + dedicatedParts
                    + " shadowSavedVsRigid=" + saved + " shadowSavedVsLod2=" + savedVsLod2
                    + " shadowDedicatedParts[body/bogies]=" + (dedicatedParts - dedicatedBogies) + "/" + dedicatedBogies
                    + " shadowSavedVsLod2ByPart[body/bogies]=" + (savedVsLod2 - bogieSavedVsLod2) + "/" + bogieSavedVsLod2
                    + " shadowDedicatedFallbacks[preparing/unavailable/uploadPending/uploadFailed]="
                    + shadowPending + "/" + shadowUnavailable + "/" + shadowUploadPending + "/" + shadowUploadFailed
                    + " | shadowFallbacks[unsupportedScript/lodPending/lodUnavailable/uploadPending/uploadFailed]="
                    + unsupportedScript + "/" + lodPending + "/" + lodUnavailable + "/" + uploadPending + "/" + uploadFailed;
        }
    }

    static void beginFrame(boolean enabled) {
        if (!enabled || !ClientConfig.LOG_VEHICLE_INSTANCING_STATS.getAsBoolean()) {
            clear();
            return;
        }
        if (current != null && (current.independentLod != GpuMemory.shadowLod()
                || current.shadow2 != GpuMemory.shadowLod2())) clear();
        if (current == null) current = new IrisShadowStats();
        current.timer.poll();
        current.main.clear();
        current.shadows.clear();
        current.simplified.clear();
    }

    public static void beginPass() {
        if (current == null) return;
        current.passes++;
        current.timer.begin();
    }

    public static void endPass() {
        if (current != null) current.timer.end();
    }

    static GpuTimeSpan timeTrack() { return current == null ? null : current.timer.track(); }
    static GpuTimeSpan timeVehicle() { return current == null ? null : current.timer.vehicle(); }

    static Model shadowModel(TrainEntity train) {
        if (current == null || train == null) return null;
        var model = current.models.computeIfAbsent(train.getModelId(), ignored -> new Model());
        model.beforeSubmission = model.total;
        return model;
    }

    static void submitted(TrainEntity train, Model shadow, boolean simplified) {
        if (current == null || train == null) return;
        if (shadow == null) current.main.add(train);
        else if (shadow.total > shadow.beforeSubmission) {
            current.shadows.add(train);
            if (simplified) current.simplified.add(train);
        }
    }

    static void endFrame() {
        if (current == null) return;
        var stats = current;
        stats.frames++;
        stats.shadowVehicles += stats.shadows.size();
        for (var train : stats.shadows) if (!stats.main.contains(train)) {
            stats.shadowOnly++;
            if (stats.simplified.contains(train)) stats.shadowOnlySimplified++;
        }
        long now = System.nanoTime();
        if (now - stats.start < 5_000_000_000L) return;
        var total = new Model();
        stats.models.values().forEach(total::add);
        LOGGER.info("Iris shadow windowMs={} frames={} passes={} independentLod={} shadow2={} shadowVehicles={} shadowOnlyVehicles={} shadowOnlySimplified={} | {} | {}",
                (now - stats.start) / 1_000_000L, stats.frames, stats.passes,
                stats.independentLod, stats.shadow2, stats.shadowVehicles, stats.shadowOnly, stats.shadowOnlySimplified,
                total.breakdown(), stats.timer.finishWindow());
        stats.models.entrySet().stream().filter(entry -> entry.getValue().total > 0)
                .sorted(Map.Entry.comparingByValue(Comparator.comparingLong((Model model) -> model.total).reversed()))
                .limit(5).forEach(entry -> LOGGER.info("Iris shadowTopModels model={} name={} {}",
                        entry.getKey(), entry.getValue().name, entry.getValue().breakdown()));
        stats.models.clear();
        stats.frames = stats.passes = stats.shadowVehicles = stats.shadowOnly = stats.shadowOnlySimplified = 0;
        stats.start = now;
    }

    static void clear() {
        if (current == null) return;
        current.timer.close();
        current = null;
    }
}
