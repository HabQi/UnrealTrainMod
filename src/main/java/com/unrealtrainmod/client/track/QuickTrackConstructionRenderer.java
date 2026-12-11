/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.track;

import com.mojang.blaze3d.vertex.PoseStack;
import com.unrealtrainmod.network.payload.QuickTrackDraftPayload;
import com.unrealtrainmod.network.payload.TrackConstructionPayload.Feedback;
import com.unrealtrainmod.track.geometry.TrackPose;
import com.unrealtrainmod.track.geometry.TrackVector;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;

final class QuickTrackConstructionRenderer {
    private static final double DISPLAY_DISTANCE_SQUARED = 128 * 128;
    private static final int SELECTED = 0xFF55FFFF;
    private static final int READY = 0xFF33FF33;
    private static final int INVALID = 0xFFFF3333;

    private QuickTrackConstructionRenderer() {}

    record PreviewSpan(List<TrackPose> poses, AABB bounds) {}
    private record VisibleAnchor(int index, TotalStationRenderer.Placement station, int color) {}

    static List<PreviewSpan> prepare(QuickTrackDraftPayload draft) {
        var spans = new ArrayList<PreviewSpan>(draft.spans().size());
        for (int i = 0; i < draft.spans().size(); i++) {
            var a = position(draft, i);
            var b = position(draft, i + 1);
            var definition = draft.spans().get(i).geometry();
            AABB bounds = new AABB(vec(a), vec(b));
            var poses = new ArrayList<TrackPose>();
            if (definition != null) {
                var curve = definition.create(a, b, draft.gauge());
                int steps = Math.max(1, (int)Math.ceil(curve.getLength() / .5));
                for (int step = 0; step <= steps; step++) {
                    var pose = curve.sample(curve.getLength() * step / steps);
                    var p = vec(pose.position());
                    bounds = bounds.minmax(new AABB(p, p));
                    poses.add(pose);
                }
            }
            spans.add(new PreviewSpan(List.copyOf(poses), bounds.inflate(1)));
        }
        return List.copyOf(spans);
    }

    static void render(RenderLevelStageEvent event, MultiBufferSource.BufferSource buffers,
                       QuickTrackDraftPayload draft, List<PreviewSpan> preview) {
        Vec3 camera = event.getCamera().getPosition();
        var anchors = new ArrayList<VisibleAnchor>();
        for (int i = 0; i < draft.anchors().size(); i++) {
            var anchor = draft.anchors().get(i);
            var point = anchor.endpoint().position();
            if (camera.distanceToSqr(vec(point)) > DISPLAY_DISTANCE_SQUARED) continue;
            boolean invalid = (i > 0 && draft.spans().get(i - 1).status() != Feedback.READY)
                    || (i < draft.spans().size() && draft.spans().get(i).status() != Feedback.READY);
            int color = anchor.id().equals(draft.selected()) ? SELECTED : invalid ? INVALID : READY;
            anchors.add(new VisibleAnchor(i, TotalStationRenderer.placement(point, direction(draft, preview, i)), color));
        }
        TotalStationRenderer.render(anchors.stream().map(VisibleAnchor::station).toList(), camera, buffers);
        var lines = buffers.getBuffer(TrackRenderTypes.PREVIEW);
        for (var anchor : anchors) TotalStationRenderer.beam(anchor.station(), camera, lines, anchor.color());
        for (int i = 0; i < preview.size(); i++) {
            var span = preview.get(i);
            if (span.bounds().distanceToSqr(camera) > DISPLAY_DISTANCE_SQUARED) continue;
            boolean invalid = draft.spans().get(i).status() != Feedback.READY;
            float red = invalid ? 1 : .2f, green = invalid ? .2f : 1;
            if (span.poses().isEmpty()) {
                TrackConstructionRenderer.line(lines, position(draft, i), position(draft, i + 1), camera, red, green);
            } else {
                TrackConstructionRenderer.rails(lines, camera, span.poses().size() - 1, span.poses()::get, red, green);
            }
        }
        buffers.endBatch(TrackRenderTypes.PREVIEW);

        var font = Minecraft.getInstance().font;
        for (var anchor : anchors) {
            var point = anchor.station().endpoint();
            var pose = new PoseStack();
            pose.translate(point.x() - camera.x, point.y() - camera.y + 1.5, point.z() - camera.z);
            pose.mulPose(event.getCamera().rotation());
            pose.scale(.025f, -.025f, .025f);
            String label = Integer.toString(anchor.index() + 1);
            font.drawInBatch(label, -font.width(label) / 2f, 0, anchor.color(), true, pose.last().pose(),
                    buffers, Font.DisplayMode.NORMAL, 0x80000000, 0xF000F0);
        }
        buffers.endBatch();
    }

    private static TrackVector direction(QuickTrackDraftPayload draft, List<PreviewSpan> preview, int index) {
        if (preview.isEmpty()) return TotalStationRenderer.horizontalDirection(0);
        boolean last = index == preview.size();
        var span = preview.get(last ? index - 1 : index).poses();
        if (!span.isEmpty()) {
            var tangent = (last ? span.getLast() : span.getFirst()).tangent();
            return last ? new TrackVector(-tangent.x(), -tangent.y(), -tangent.z()) : tangent;
        }
        var point = position(draft, index);
        var other = position(draft, last ? index - 1 : index + 1);
        double x = other.x() - point.x(), y = other.y() - point.y(), z = other.z() - point.z();
        return x == 0 && y == 0 && z == 0 ? TotalStationRenderer.horizontalDirection(0) : new TrackVector(x, y, z);
    }

    private static TrackVector position(QuickTrackDraftPayload draft, int index) {
        return draft.anchors().get(index).endpoint().position();
    }

    private static Vec3 vec(TrackVector point) { return new Vec3(point.x(), point.y(), point.z()); }
}
