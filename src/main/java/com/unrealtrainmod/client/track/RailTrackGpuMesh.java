/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.track;

import com.unrealtrainmod.track.geometry.TrackVector;
import com.unrealtrainmod.track.mesh.RailInstanceLayout;
import com.unrealtrainmod.track.mesh.RailTrackMeshData;
import com.unrealtrainmod.track.model.RailDefinition;
import net.minecraft.world.phys.AABB;

/** Authored static rail source, independent of vehicle GPU geometry. */
final class RailTrackGpuMesh extends TrackStaticMesh {
    final RailTrackMeshData data;
    final SubmissionStats.Kind kind;
    final int turnoutIndex;
    private final AABB bounds;
    private final long triangles;
    private final PageDomain pageDomain;
    final RailInstanceLayout.Group instances;
    final TrackInstanceStats.Key statsKey;
    final PackRailPotential.Source pack;

    RailTrackGpuMesh(RailTrackMeshData data) {
        this(data,PageDomain.FIXED);
    }
    RailTrackGpuMesh(RailTrackMeshData data, PageDomain pageDomain) {
        this(data, pageDomain, null, null);
    }
    RailTrackGpuMesh(RailTrackMeshData data, PageDomain pageDomain, RailInstanceLayout.Group instances,
                     PackRailPotential.Source pack) {
        this(data, pageDomain, instances, pack, SubmissionStats.Kind.ASSEMBLY_MODEL, null);
    }
    RailTrackGpuMesh(RailTrackMeshData data, PageDomain pageDomain, RailInstanceLayout.Group instances,
                     PackRailPotential.Source pack, SubmissionStats.Kind staticKind, String modelId) {
        this.data = data;
        this.pageDomain = pageDomain;
        turnoutIndex = turnout() ? NativeTurnoutStats.IDS.indexOf(modelId) : -1;
        this.instances = instances;
        triangles = (data == null ? 0 : data.triangleCount()) + (instances == null ? 0 : instances.triangles());
        this.pack = pack;
        String texture = instances == null ? "" : instances.batches().getFirst().source().texture().toString();
        if (turnout()) kind = SubmissionStats.Kind.TURNOUT;
        else if (pageDomain.endpoint()) kind = SubmissionStats.Kind.ENDPOINT;
        else if (staticKind.packTurnout()) kind = staticKind;
        else if (pack != null) kind = pack.format() == RailDefinition.Format.IR_OBJ
                ? SubmissionStats.Kind.IR : SubmissionStats.Kind.RTM;
        else if (instances != null) kind = texture.endsWith("/r3.png") ? SubmissionStats.Kind.R3 : SubmissionStats.Kind.R4;
        else kind = staticKind;
        String id = kind.packTurnout() ? modelId : turnout() ? "native_turnout" : pack == null ? texture : pack.id();
        statsKey = instances == null && !kind.packTurnout() ? null : new TrackInstanceStats.Key(id, pageDomain.trackTier(), kind);
        boolean residual = data != null && !data.batches().isEmpty();
        var b = instances == null || residual ? data.bounds() : instances.batches().getFirst().bounds();
        var box = new AABB(b.minX(), b.minY(), b.minZ(), b.maxX(), b.maxY(), b.maxZ());
        if (instances != null) for (int i = residual ? 0 : 1; i < instances.batches().size(); i++) {
            var other = instances.batches().get(i).bounds();
            box = box.minmax(new AABB(other.minX(), other.minY(), other.minZ(), other.maxX(), other.maxY(), other.maxZ()));
        }
        bounds = box.inflate(0.001);
    }

    @Override public AABB bounds() { return bounds; }
    @Override public TrackVector origin() { return instances == null ? data.origin() : instances.batches().getFirst().layout().origin(); }
    boolean canInstanceTrack() {
        return instances != null && !turnout() && (kind.packTurnout()
                ? PackRailLayouts.TURNOUTS : pack == null || PackRailLayouts.ENABLED);
    }
    boolean turnout() { return pageDomain.nativeFixed(); }
    @Override public boolean isEmpty() { return triangles == 0; }
    @Override long triangleCount() { return triangles; }
    @Override public int source() { return TrackRenderStats.RAIL_MODEL; }
    @Override public boolean texturesReady() {
        boolean ready = true;
        if (instances != null) {
            for (var batch : instances.batches()) ready &= com.unrealtrainmod.client.texture.MaterialTexture.ready(batch.source().texture());
        }
        if (data != null) {
            for (var batch : data.batches()) ready &= com.unrealtrainmod.client.texture.MaterialTexture.ready(batch.texture());
        }
        return ready;
    }
    @Override PageDomain pageDomain() { return pageDomain; }
    @Override void register(TrackStaticBuffers buffers, int structure) {
        if (instances != null && turnout()) buffers.addTurnout(this, structure);
        else if (instances != null) buffers.addRail(this, structure);
        else buffers.add(this, data, structure);
    }
}
