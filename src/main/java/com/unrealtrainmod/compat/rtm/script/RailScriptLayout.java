/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.compat.rtm.script;

import com.unrealtrainmod.client.track.PackRailProxy;
import com.unrealtrainmod.track.geometry.TrackGeometry;
import com.unrealtrainmod.track.geometry.TrackPose;
import com.unrealtrainmod.track.mesh.RailModuleLayout;
import com.unrealtrainmod.track.mesh.RailTrackMeshBuilder.RtmEndGrid;
import com.unrealtrainmod.track.mesh.RailTrackMeshBuilder.Source;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import net.minecraft.core.BlockPos;
import org.joml.Matrix4f;

/** One ordinary static capture. Decide the layout before assigning any draw to a chunk. */
final class RailScriptLayout {
    private record Draw(Matrix4f pose, List<Source> sources, int sample) {}

    private final PackRailProxy.ScriptParts parts;
    private final TrackGeometry geometry;
    private final BlockPos start;
    private final double scale;
    private final List<Draw> draws = new ArrayList<>();
    private int split = -1;
    private boolean custom;

    RailScriptLayout(PackRailProxy.ScriptParts parts, TrackGeometry geometry, BlockPos start, double scale) {
        this.parts = parts;
        this.geometry = geometry;
        this.start = start;
        this.scale = scale;
    }

    void begin(RailScriptMap map, boolean identity) {
        custom |= split >= 0 || !identity || map.geometry() != geometry;
        split = map.getSplitCount();
    }

    void add(Matrix4f pose, List<Source> sources, int sample) {
        draws.add(new Draw(pose, sources, sample));
    }

    void commit(RailStaticSnapshot snapshot, RailScriptTile tile) {
        if (custom || split < 0) {
            for (var draw : draws) snapshot.add(draw.pose(), draw.sources());
            return;
        }
        if (fit(snapshot)) return;
        // Mixed periods (e.g. three rail rows and four ballast rows) do not form a
        // whole-track module. Their sleeper parts still share the same end grid.
        var joints = new RailSleeperJoints(parts, tile);
        for (var draw : draws) joints.add(snapshot, draw.pose(), draw.sources());
    }

    private boolean fit(RailStaticSnapshot snapshot) {
        var repeated = new ArrayList<Draw>();
        var explicit = new ArrayList<Draw>();
        for (var draw : draws) {
            if (draw.sample() < 0) explicit.add(draw);
            else repeated.add(draw);
        }
        if (repeated.isEmpty()) return false;
        // Some scripts draw each sleeper separately and let renderStaticParts supply rails and ballast.
        // Only move such draws when there is exactly one identical companion at every sample.
        boolean companion = !explicit.isEmpty();
        if (companion && (explicit.size() != split + 1 || repeated.size() != explicit.size())) return false;
        var extras = companion ? explicit.getFirst().sources() : List.<Source>of();
        var variants = new HashMap<List<Source>, RailModuleLayout.Module>();
        int phase = repeated.getFirst().sample(), rows = 0;
        double offset = 0, width = 0, halfLength = 0, coverage = Double.POSITIVE_INFINITY;
        for (int i = 0; i < repeated.size(); i++) {
            var draw = repeated.get(i);
            if (companion) {
                var extra = explicit.get(i);
                if (!extra.sources().equals(extras) || !extra.pose().equals(draw.pose(), .0001f))
                    return false;
            }
            var fit = variants.computeIfAbsent(draw.sources(), sources -> {
                if (!companion) return parts.fit(sources);
                var combined = new ArrayList<>(sources);
                combined.addAll(extras);
                return parts.fit(combined);
            });
            if (fit == null) return false;
            if (i == 0) {
                rows = fit.rows();
                offset = fit.offset();
                if (phase >= rows || Math.abs(offset + phase * .5 - (rows - 1) * .25) > .001) return false;
            }
            if (fit.rows() != rows || Math.abs(fit.offset() - offset) > .001 || draw.sample() != phase + i * rows)
                return false;
            width = Math.max(width, fit.width());
            halfLength = Math.max(halfLength, fit.halfLength());
            coverage = Math.min(coverage, fit.coverage());
        }
        if (repeated.getLast().sample() + rows <= split) return false;

        double period = rows * RtmEndGrid.PITCH;
        var module = new RailModuleLayout.Module(rows, offset, width, halfLength, coverage);
        int count = repeated.size();
        long needed = RailModuleLayout.count(geometry.getLength(), period * scale, coverage * scale);
        // Only omit a redundant implicit last sample, or reuse one selected multi-row group.
        if (!companion && count > 1 && repeated.getLast().sample() == split && needed < count) count--;
        if (count * coverage * scale < geometry.getLength()) {
            if (companion || rows == 1 || (count + 1) * coverage * scale < geometry.getLength()) return false;
            count++;
        }

        var plan = new RailModuleLayout(geometry, module, scale, period, count);
        if (count < repeated.size() && plan.locked() * period * scale < RtmEndGrid.REACH) {
            var full = new RailModuleLayout(geometry, module, scale, period, repeated.size());
            if (full.locked() > plan.locked()) {
                count = repeated.size();
                plan = full;
            }
        }
        var poses = new Matrix4f[count];
        for (int i = 0; i < count; i++) poses[i] = pose(plan.pose(i), -offset * scale);
        int extra = count > repeated.size() ? (count - 2) / 2 : -1;
        int index = 0, other = 0;
        for (var draw : draws) {
            int slot = draw.sample() < 0 ? other++ : index++;
            if (slot == extra) {
                snapshot.add(poses[slot], draw.sources());
                slot = index++;
            }
            if (slot < count) snapshot.add(draw.pose().set(poses[slot]), draw.sources());
        }
        return true;
    }

    private Matrix4f pose(TrackPose frame, double shift) {
        var p = frame.position();
        return new Matrix4f().translation((float)(p.x() - start.getX()), (float)(p.y() - start.getY()),
                        (float)(p.z() - start.getZ()))
                .rotateY((float)Math.toRadians(RailScriptMap.yaw(frame)))
                .rotateX((float)Math.toRadians(-RailScriptMap.pitch(frame)))
                .translate(0, 0, (float)shift).scale((float)scale);
    }
}
