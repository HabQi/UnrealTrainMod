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
import java.util.HashMap;
import java.util.List;
import net.minecraft.core.BlockPos;
import org.joml.Matrix4f;

/** Captures rigid placements while the script's tile and map are bound. */
final class RailScriptDrawContext extends ScriptMatrixContext {
    private final BlockPos start;
    private final double scale;
    private final RailTrackMeshBuilder.Filter filter;
    private final RailStaticSnapshot statics;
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
    void captureDynamic(TrackPartSnapshot previous) { dynamicParts = new ArrayList<>(); previousDynamic = previous; }
    TrackPartSnapshot snapshot() { return new TrackPartSnapshot(dynamicParts); }

    void repeat(RailScriptMap map, List<RailTrackMeshBuilder.Source> sources, double x, double y, double z) {
        if (isCompiling()) {
            record(context -> ((RailScriptDrawContext)context).repeat(map, sources, x, y, z));
            return;
        }
        if (statics == null) throw new IllegalArgumentException("Dynamic renderStaticParts is not a rigid part draw");

        // Keep the callback order and share one decision across all materials of an object.
        int split = map.getSplitCount(), count = split + 1;
        var selection = new HashMap<String, boolean[]>();
        for (var source : sources) {
            if (selection.containsKey(source.part())) continue;
            boolean[] allowed = new boolean[count];
            for (int i = 0; i < count; i++) allowed[i] = filter.shouldRender(source.part(), i, count);
            selection.put(source.part(), allowed);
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
                    drawAt(map.sample(split, i), anchor.x(), anchor.y(), anchor.z(), List.copyOf(selected));
                }
            }
        } finally { pop(); }
    }

    void draw(List<RailTrackMeshBuilder.Source> sources) {
        if (isCompiling()) {
            record(context -> ((RailScriptDrawContext)context).draw(sources));
            return;
        }
        if (sources.isEmpty()) return;
        var transform = new Matrix4f(pose.last().pose()).scale((float)scale);
        if (statics != null) {
            statics.add(transform, sources);
            return;
        }
        for (var source : sources) {
            int index = dynamicParts.size();
            var previous = previousDynamic != null && index < previousDynamic.parts().size()
                    ? previousDynamic.parts().get(index) : null;
            dynamicParts.add(previous != null && previous.source() == source && previous.transform().equals(transform)
                    ? previous : new TrackPartSnapshot.Part(source, transform));
        }
    }

    void drawAlong(RailScriptMap map, int split, int first, int last, RailScriptMap.Position anchor,
                   List<RailTrackMeshBuilder.Source> sources) {
        double height = anchor.posY - RailScriptMap.HEIGHT_OFFSET;
        for (int index = first; index <= last; index++) {
            drawAt(map.sample(split, index), anchor.posX, height, anchor.posZ, sources);
        }
    }

    private void drawAt(TrackPose frame, double x, double y, double z, List<RailTrackMeshBuilder.Source> sources) {
        var p = frame.position();
        push();
        try {
            translate((float)(p.x() - x), (float)(p.y() - y), (float)(p.z() - z));
            rotate(RailScriptMap.yaw(frame), 0, 1, 0);
            rotate(-RailScriptMap.pitch(frame), 1, 0, 0);
            draw(sources);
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
