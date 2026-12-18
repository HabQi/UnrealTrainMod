/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.renderer.instancing;

import com.unrealtrainmod.client.model.LoadedModel;
import com.unrealtrainmod.client.model.LoadedModel.Detail;
import com.unrealtrainmod.model.IndexedMesh;
import com.unrealtrainmod.vehicle.VehiclePartRole;
import java.util.Arrays;
import net.minecraft.world.phys.AABB;
import org.joml.Matrix4f;
import org.slf4j.Logger;

/** Compare complete vehicle parts with finer opaque source ranges, without filtering any draws. */
public final class VehicleVisibilityPotential {
    private static final class Totals {
        long tested, outside, triangles, rejected;

        void add(long tris, boolean culled) {
            tested++;
            triangles += tris;
            if (culled) { outside++; rejected += tris; }
        }

        @Override public String toString() { return rejected + "/" + triangles; }
    }

    private final Totals parts = new Totals(), ranges = new Totals(), wheel = new Totals();
    private final Totals[] roles = new Totals[VehiclePartRole.values().length], lods = new Totals[Detail.values().length];
    private int vehicle;
    private boolean sampled, incomplete, partialPart;
    private LoadedModel.Instance part;
    private AABB box;
    private long partTriangles, views, completeViews, vehicles, inputs, pending, missing, invalid, skippedTris;
    private long scanned, boundsNanos, cpuNanos;

    VehicleVisibilityPotential() {
        Arrays.setAll(roles, i -> new Totals());
        Arrays.setAll(lods, i -> new Totals());
    }

    void range(LoadedModel.Instance instance, Detail detail, IndexedMesh mesh, int first, int count,
               Matrix4f pose, boolean isWheel) {
        long start = System.nanoTime();
        sampled = true;
        var pass = VehiclePartCulling.current();
        if (pass != null && vehicle != pass.vehicle) { vehicles++; vehicle = pass.vehicle; }
        if (part != instance) {
            finishPart();
            part = instance;
        }
        inputs++;
        int triangles = count / 3;
        long before = pass == null ? 0 : pass.buildNanos;
        long indices = pass == null ? 0 : pass.scanned;
        var reason = pass == null ? VehiclePartCulling.Skip.MISSING_VIEW : pass.sample(mesh, first, count, pose);
        if (pass != null) {
            boundsNanos += pass.buildNanos - before;
            scanned += pass.scanned - indices;
        }
        if (reason == null) {
            var world = pass.sampleBox();
            boolean outside = !pass.visible(world);
            ranges.add(triangles, outside);
            roles[instance.definition().role().ordinal()].add(triangles, outside);
            lods[detail.ordinal()].add(triangles, outside);
            if (isWheel) wheel.add(triangles, outside);
            box = box == null ? world : box.minmax(world);
            partTriangles += triangles;
            cpuNanos += System.nanoTime() - start;
            return;
        }
        switch (reason) {
            case PENDING -> pending++;
            case MISSING_VIEW -> missing++;
            case INVALID_POSE -> invalid++;
        }
        incomplete = partialPart = true;
        skippedTris += triangles;
        cpuNanos += System.nanoTime() - start;
    }

    private void finishPart() {
        if (box != null && !partialPart) parts.add(partTriangles, !VehiclePartCulling.current().visible(box));
        part = null;
        box = null;
        partTriangles = 0;
        partialPart = false;
    }

    /** Evaluate the final union while the submitting entity's frustum is still in effect. */
    public void finishParts() {
        long start = System.nanoTime();
        finishPart();
        cpuNanos += System.nanoTime() - start;
    }

    void finishView() {
        if (sampled) {
            views++;
            if (!incomplete) completeViews++;
        }
        vehicle = 0;
        sampled = incomplete = false;
    }

    void log(Logger logger, String scene) {
        if (views == 0) return;
        logger.info("Vehicle visibility potential [{}] sampledViews={} completeViews={} vehicles={} "
                        + "parts={} outsideParts={} partTris={} outsidePartTris={} inputs={} ranges={} outsideRanges={} "
                        + "rangeTris={} outsideRangeTris={} pendingBounds={} missingView={} invalidPose={} skippedTris={} "
                        + "scannedIndices={} buildMsPerSample={} checkMsPerSample={} partGpuBytesPerView={} rangeGpuBytesPerView={} "
                        + "(remaining opaque ranges, sample totals, hypothetical)",
                scene, views, completeViews, vehicles, parts.tested, parts.outside, parts.triangles, parts.rejected,
                inputs, ranges.tested, ranges.outside, ranges.triangles, ranges.rejected, pending, missing, invalid,
                skippedTris, scanned, boundsNanos / (views * 1e6), (cpuNanos - boundsNanos) / (views * 1e6),
                // Two vec4 bounds plus one index, excluding alignment and indirect commands.
                parts.tested * 36 / views, ranges.tested * 36 / views);
        logger.info("Vehicle visibility breakdown [{}] sampledViews={} body={} frontBogie={} rearBogie={} "
                        + "additionalBogie={} irWheel={} full={} rigid={} reduced={} (outside/tested range triangles)",
                scene, views, roles[VehiclePartRole.BODY.ordinal()], roles[VehiclePartRole.FRONT_BOGIE.ordinal()],
                roles[VehiclePartRole.REAR_BOGIE.ordinal()], roles[VehiclePartRole.ADDITIONAL_BOGIE.ordinal()], wheel,
                lods[Detail.FULL.ordinal()], lods[Detail.RIGID.ordinal()], lods[Detail.REDUCED.ordinal()]);
    }
}
