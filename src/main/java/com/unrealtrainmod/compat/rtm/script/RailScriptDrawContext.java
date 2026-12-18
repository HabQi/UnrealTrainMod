/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.compat.rtm.script;

import com.mojang.blaze3d.vertex.PoseStack;
import com.unrealtrainmod.client.track.TrackPartSnapshot;
import com.unrealtrainmod.track.geometry.TrackPose;
import com.unrealtrainmod.track.mesh.RailTrackMeshBuilder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import net.minecraft.core.BlockPos;
import org.joml.Matrix4f;

/** Captures rigid placements while the script's tile and map are bound. */
final class RailScriptDrawContext extends ScriptMatrixContext {
    private final BlockPos start;
    private final double scale;
    private final RailTrackMeshBuilder.Filter filter;
    private final RailStaticSnapshot statics;
    private boolean normalTrack;
    private RailScriptMap[] fourPointMaps;
    private RailScriptLayout layout;
    private RailSleeperJoints turnout;
    private List<TrackPartSnapshot.Part> dynamicParts;
    private TrackPartSnapshot previousDynamic;

    RailScriptDrawContext(BlockPos start, double scale, RailTrackMeshBuilder.Filter filter, RailStaticSnapshot statics) {
        super(new PoseStack());
        this.start = start;
        this.scale = scale;
        this.filter = filter;
        this.statics = statics;
    }

    double modelScale() { return scale; }
    void fourPoint(RailScriptMap[] maps) { fourPointMaps = maps; }
    void turnout(RailSleeperJoints turnout) { this.turnout = turnout; }
    void normalTrack(RailScriptLayout layout) {
        normalTrack = true;
        this.layout = layout;
    }
    void captureDynamic(TrackPartSnapshot previous) { dynamicParts = new ArrayList<>(); previousDynamic = previous; }
    TrackPartSnapshot snapshot() { return new TrackPartSnapshot(dynamicParts); }

    void repeat(RailScriptMap map, List<RailTrackMeshBuilder.Source> sources, double x, double y, double z) {
        if (isCompiling()) {
            record(context -> ((RailScriptDrawContext)context).repeat(map, sources, x, y, z));
            return;
        }
        if (statics == null) throw new IllegalArgumentException("Dynamic renderStaticParts is not a rigid part draw");

        if (fourPointMaps != null) {
            int total = 0, offset = 0;
            for (var path : fourPointMaps) total += path.getSplitCount() + 1;
            for (var path : fourPointMaps) {
                repeatPath(path, sources, x, y, z, offset, total);
                offset += path.getSplitCount() + 1;
            }
        } else {
            repeatPath(map, sources, x, y, z, 0, map.getSplitCount() + 1);
        }
    }

    private void repeatPath(RailScriptMap map, List<RailTrackMeshBuilder.Source> sources,
                            double x, double y, double z, int offset, int total) {
        // RTM filters by sample, then object. Its len is the matrix count, not the split count.
        int split = map.getSplitCount(), count = split + 1;
        var selection = new LinkedHashMap<String, boolean[]>();
        for (var source : sources) selection.computeIfAbsent(source.part(), ignored -> new boolean[count]);
        if (normalTrack || fourPointMaps != null) {
            for (int i = 0; i < count; i++) for (var entry : selection.entrySet()) {
                int pos = offset + i;
                if (pos != 0 && pos != total - 1 && entry.getKey().startsWith("side")) continue;
                entry.getValue()[i] = filter.shouldRender(entry.getKey(), pos, total);
            }
        } else {
            // Keep the existing three-point and legacy script contract.
            for (var entry : selection.entrySet()) for (int i = 0; i < count; i++)
                entry.getValue()[i] = filter.shouldRender(entry.getKey(), i, split);
        }

        if (layout != null) {
            boolean identity = x == 0 && y == 0 && z == 0 && pose.last().pose().equals(new Matrix4f());
            layout.begin(map, identity);
        }
        push();
        try {
            // Match the script's start-block offset followed by a displacement from sample zero.
            var anchor = map.sample(split, 0).position();
            translate((float)(x + (anchor.x() - start.getX())), (float)(y + (anchor.y() - start.getY())),
                    (float)(z + (anchor.z() - start.getZ())));
            var selected = new ArrayList<RailTrackMeshBuilder.Source>();
            for (int i = 0; i < count; i++) {
                selected.clear();
                for (var source : sources) {
                    if (selection.get(source.part())[i]) selected.add(source);
                }
                if (!selected.isEmpty()) {
                    drawAt(map.sample(split, i), anchor.x(), anchor.y(), anchor.z(), List.copyOf(selected), i);
                }
            }
        } finally { pop(); }
    }

    void draw(List<RailTrackMeshBuilder.Source> sources) {
        draw(sources, false);
    }

    private void draw(List<RailTrackMeshBuilder.Source> sources, boolean fixed) {
        if (sources.isEmpty()) return;
        if (isCompiling()) {
            record(context -> ((RailScriptDrawContext)context).draw(sources, true));
            return;
        }
        submit(sources, -1, fixed);
    }

    private void submit(List<RailTrackMeshBuilder.Source> sources, int sample, boolean fixed) {
        var transform = new Matrix4f(pose.last().pose()).scale((float)scale);
        if (statics != null) {
            if (layout != null) layout.add(transform, sources, sample);
            else if (turnout != null && sample >= 0) turnout.add(statics, transform, sources);
            else statics.add(transform, sources);
            return;
        }
        for (var source : sources) {
            var matrix = fixed && turnout != null ? turnout.align(source, transform) : transform;
            int index = dynamicParts.size();
            var previous = previousDynamic != null && index < previousDynamic.parts().size()
                    ? previousDynamic.parts().get(index) : null;
            dynamicParts.add(previous != null && previous.source() == source && previous.transform().equals(matrix)
                    ? previous : new TrackPartSnapshot.Part(source, matrix));
        }
    }

    void drawAlong(RailScriptMap map, int split, int first, int last, RailScriptMap.Position anchor,
                   List<RailTrackMeshBuilder.Source> sources) {
        double height = anchor.posY - RailScriptMap.HEIGHT_OFFSET;
        for (int index = first; index <= last; index++) {
            drawAt(map.sample(split, index), anchor.posX, height, anchor.posZ, sources, -1);
        }
    }

    private void drawAt(TrackPose frame, double x, double y, double z, List<RailTrackMeshBuilder.Source> sources, int sample) {
        var p = frame.position();
        push();
        try {
            translate((float)(p.x() - x), (float)(p.y() - y), (float)(p.z() - z));
            rotate(RailScriptMap.yaw(frame), 0, 1, 0);
            rotate(-RailScriptMap.pitch(frame), 1, 0, 0);
            if (sample < 0) draw(sources, true);
            else submit(sources, sample, true);
        } finally { pop(); }
    }

    @Override void brightness(int value) {
        if (isCompiling()) { record(context -> context.brightness(value)); return; }
        ScriptDiagnostics.unsupported("rail script brightness", "native world lighting is used for vertices and rigid part instances; previews stay full bright");
    }

    @Override void directionalLighting(boolean value) {
        if (isCompiling()) { record(context -> context.directionalLighting(value)); return; }
        ScriptDiagnostics.unsupported("rail script directional lighting", "cached rail meshes retain native directional lighting");
    }

    @Override void discard() {}
}
