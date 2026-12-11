/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.track;

import static com.unrealtrainmod.client.track.TrackConstructionLines.WHITE;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.unrealtrainmod.network.payload.QuickTrackDraftPayload;
import com.unrealtrainmod.network.payload.TrackConstructionPayload.Feedback;
import com.unrealtrainmod.track.TrackGeometryDefinition;
import com.unrealtrainmod.track.block.TrackBlockVolume;
import com.unrealtrainmod.track.construction.QuickTrackGeometry;
import com.unrealtrainmod.track.construction.QuickTrackGeometry.Controls;
import com.unrealtrainmod.track.construction.QuickTrackGeometry.Side;
import com.unrealtrainmod.track.geometry.TrackGeometry;
import com.unrealtrainmod.track.geometry.TrackVector;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;

final class QuickTrackConstructionRenderer {
    private static final double DISPLAY_DISTANCE_SQUARED = 128 * 128;
    private static final int SELECTED = 0xFF55FFFF;
    private static final int READY = 0xFF33FF33;
    private static final int INVALID = 0xFFFF3333;
    private static final int PENDING = 0xFFFFCC33;
    private static final int HANDLE = 0xFF55AAFF;
    private static final double HANDLE_RADIUS = .25;
    static final List<Side> HANDLE_SIDES = List.of(Side.INCOMING, Side.OUTGOING);

    private QuickTrackConstructionRenderer() {}

    record Preview(List<PreviewSpan> spans, List<PreviewSpan> blueprint, List<TrackConstructionLines.Edge> outline) {
        static final Preview EMPTY = new Preview(List.of(), List.of(), List.of());
    }

    record PreviewSpan(TrackConstructionLines.Wireframe wireframe, TrackVector startTangent, TrackVector endTangent,
                       AABB bounds, Map<BlockPos, Integer> volume, int localColor) {
        int color(QuickTrackDraftPayload draft, int index) {
            if (localColor != 0) return localColor;
            return draft.spans().get(index).status() == Feedback.READY ? READY : INVALID;
        }
    }
    private record VisibleAnchor(int index, TotalStationRenderer.Placement station, int color) {}

    static Preview prepare(QuickTrackDraftPayload draft) {
        var spans = new ArrayList<PreviewSpan>(draft.spans().size());
        for (int i = 0; i < draft.spans().size(); i++) {
            var a = position(draft, i);
            var b = position(draft, i + 1);
            var definition = draft.spans().get(i).geometry();
            spans.add(prepareSpan(a, b, definition == null ? null : definition.create(a, b, draft.gauge()), 0));
        }
        var blueprint = new ArrayList<PreviewSpan>();
        if (draft.blueprint() != null) for (var piece : draft.blueprint().pieces()) {
            var geometry = piece.geometry().create(piece.start(), piece.end(), piece.gauge());
            blueprint.add(prepareSpan(piece.start(), piece.end(), geometry, piece.valid() ? READY : INVALID));
        }
        return withOutline(spans, blueprint);
    }

    static Preview prepareDrag(QuickTrackDraftPayload draft, Preview original, int index, Controls controls) {
        var points = draft.anchors().stream().map(anchor -> anchor.endpoint().position()).toList();
        var edited = new ArrayList<>(draft.anchors().stream().map(QuickTrackDraftPayload.Anchor::controls).toList());
        edited.set(index, controls);
        var solved = QuickTrackGeometry.solve(points, draft.gauge(), draft.startGrade(), draft.endGrade(), edited);
        var spans = new ArrayList<>(original.spans());
        // Changing the neighboring arc lengths can also change the slopes one span farther out.
        for (int i = Math.max(0, index - 2); i < Math.min(solved.size(), index + 2); i++) {
            var span = solved.get(i);
            var definition = span.geometry() == null ? null : TrackGeometryDefinition.from(span.geometry());
            if (Objects.equals(definition, draft.spans().get(i).geometry())) continue;
            spans.set(i, prepareSpan(points.get(i), points.get(i + 1), span.geometry(),
                    span.tooLong() || span.geometry() == null ? INVALID : PENDING));
        }
        return withOutline(spans, List.of());
    }

    private static PreviewSpan prepareSpan(TrackVector a, TrackVector b, TrackGeometry geometry, int localColor) {
        AABB bounds = new AABB(vec(a), vec(b));
        if (geometry == null) return new PreviewSpan(null, null, null, bounds.inflate(1), Map.of(), localColor);
        Map<BlockPos, Integer> volume = new HashMap<>();
        try {
            for (var piece : QuickTrackGeometry.constructionPieces(geometry)) {
                TrackBlockVolume.create(piece).forEach((pos, height) -> volume.merge(pos, height, Math::max));
            }
        } catch (IllegalArgumentException exception) {
            volume.clear();
            if (localColor != 0) localColor = INVALID;
        }
        var poses = TrackConstructionLines.sample(geometry);
        for (var pose : poses) {
            var p = vec(pose.position());
            bounds = bounds.minmax(new AABB(p, p));
        }
        return new PreviewSpan(TrackConstructionLines.wireframe(poses, true, true), poses.getFirst().tangent(),
                poses.getLast().tangent(), bounds.inflate(1), volume, localColor);
    }

    private static Preview withOutline(List<PreviewSpan> spans, List<PreviewSpan> blueprint) {
        var volume = new HashMap<BlockPos, Integer>();
        for (var span : blueprint.isEmpty() ? spans : blueprint) {
            span.volume().forEach((pos, height) -> volume.merge(pos, height, Math::max));
        }
        return new Preview(List.copyOf(spans), List.copyOf(blueprint), TrackConstructionLines.outline(volume));
    }

    static void render(RenderLevelStageEvent event, MultiBufferSource.BufferSource buffers,
                       QuickTrackDraftPayload draft, Preview preview, Controls dragging, Side draggedSide) {
        Vec3 camera = event.getCamera().getPosition();
        var spans = preview.spans();
        var anchors = new ArrayList<VisibleAnchor>();
        for (int i = 0; i < draft.anchors().size(); i++) {
            var anchor = draft.anchors().get(i);
            var point = anchor.endpoint().position();
            if (camera.distanceToSqr(vec(point)) > DISPLAY_DISTANCE_SQUARED) continue;
            boolean invalid = (i > 0 && spans.get(i - 1).color(draft, i - 1) == INVALID)
                    || (i < spans.size() && spans.get(i).color(draft, i) == INVALID);
            int color = anchor.id().equals(draft.selected()) ? SELECTED : invalid ? INVALID : READY;
            anchors.add(new VisibleAnchor(i, TotalStationRenderer.placement(point, direction(draft, spans, i)), color));
        }
        TotalStationRenderer.render(TotalStationRenderer.Variant.TRACK,
                anchors.stream().map(VisibleAnchor::station).toList(), camera, buffers);
        var lines = buffers.getBuffer(TrackRenderTypes.PREVIEW);
        for (var anchor : anchors) TotalStationRenderer.beam(anchor.station(), camera, lines, anchor.color());
        for (var anchor : draft.anchors()) {
            if (anchor.id().equals(draft.selected())) {
                renderHandles(lines, camera, anchor.endpoint().position(), dragging == null ? anchor.controls() : dragging, draggedSide);
                break;
            }
        }
        for (int i = 0; i < spans.size() && preview.blueprint().isEmpty(); i++) {
            var span = spans.get(i);
            if (span.bounds().distanceToSqr(camera) > DISPLAY_DISTANCE_SQUARED) continue;
            int color = span.color(draft, i);
            if (span.wireframe() == null) {
                TrackConstructionLines.line(lines, position(draft, i), position(draft, i + 1), camera, color);
            } else {
                span.wireframe().render(lines, camera, color, color);
            }
        }
        for (var span : preview.blueprint()) {
            if (span.bounds().distanceToSqr(camera) > DISPLAY_DISTANCE_SQUARED) continue;
            span.wireframe().render(lines, camera, span.localColor(), span.localColor());
        }
        for (var edge : preview.outline()) {
            var start = edge.start();
            if (camera.distanceToSqr(start.x(), start.y(), start.z()) <= DISPLAY_DISTANCE_SQUARED) {
                edge.render(lines, camera, WHITE);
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

    private static void renderHandles(VertexConsumer lines, Vec3 camera, TrackVector point, Controls controls, Side draggedSide) {
        if (controls == null) return;
        var origin = new TrackVector(point.x(), point.y() + QuickTrackGeometry.HANDLE_HEIGHT, point.z());
        for (var side : HANDLE_SIDES) {
            if (controls.length(side) == 0) continue;
            var handle = controls.displayPoint(point, side);
            var bounds = handleBox(handle);
            if (bounds.distanceToSqr(camera) > DISPLAY_DISTANCE_SQUARED) continue;
            int color = side == draggedSide ? PENDING : controls.locked() ? WHITE : HANDLE;
            TrackConstructionLines.line(lines, origin, handle, camera, color);
            float red = ((color >> 16) & 255) / 255f, green = ((color >> 8) & 255) / 255f, blue = (color & 255) / 255f;
            LevelRenderer.renderLineBox(new PoseStack(), lines, bounds.minX - camera.x, bounds.minY - camera.y, bounds.minZ - camera.z,
                    bounds.maxX - camera.x, bounds.maxY - camera.y, bounds.maxZ - camera.z, red, green, blue, 1);
        }
    }

    static AABB handleBox(TrackVector point) {
        return new AABB(point.x() - HANDLE_RADIUS, point.y() - HANDLE_RADIUS, point.z() - HANDLE_RADIUS,
                point.x() + HANDLE_RADIUS, point.y() + HANDLE_RADIUS, point.z() + HANDLE_RADIUS);
    }

    private static TrackVector direction(QuickTrackDraftPayload draft, List<PreviewSpan> preview, int index) {
        if (preview.isEmpty()) return TotalStationRenderer.horizontalDirection(0);
        boolean last = index == preview.size();
        var span = preview.get(last ? index - 1 : index);
        if (span.wireframe() != null) {
            var tangent = last ? span.endTangent() : span.startTangent();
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
