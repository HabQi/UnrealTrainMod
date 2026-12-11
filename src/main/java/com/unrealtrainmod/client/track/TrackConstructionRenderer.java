/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.track;

import static com.unrealtrainmod.client.track.TrackConstructionLines.WHITE;
import static com.unrealtrainmod.client.track.TrackConstructionLines.line;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.unrealtrainmod.network.payload.TrackConstructionPayload.Feedback;
import com.unrealtrainmod.track.TrackPlacementGeometry;
import com.unrealtrainmod.track.geometry.TrackPoint;
import com.unrealtrainmod.track.geometry.TrackVector;
import com.unrealtrainmod.track.geometry.VerticalTrackGeometry;
import java.util.ArrayList;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;

/** Immediate construction instruments and lines, separate from the formal track cache. */
public final class TrackConstructionRenderer {
    private static final int RAIL_GREEN = 0xFF33FF33;
    private static final int INVALID = 0xFFFF3333;

    private TrackConstructionRenderer() {}

    public static void render(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_SOLID_BLOCKS) return;
        var state = ClientTrackConstruction.INSTANCE;
        var quick = ClientQuickTrackConstruction.INSTANCE;
        boolean showQuick = quick.isActive();
        if (!showQuick && !state.isActive()) return;
        var previousShader = RenderSystem.getShader();
        float[] previousColor = RenderSystem.getShaderColor().clone();
        var modelView = RenderSystem.getModelViewStack();
        modelView.pushMatrix();
        modelView.set(event.getModelViewMatrix());
        RenderSystem.applyModelViewMatrix();
        try (var bytes = new ByteBufferBuilder(4096)) {
            RenderSystem.setShaderColor(1, 1, 1, 1);
            var buffers = MultiBufferSource.immediate(bytes);
            if (showQuick) {
                QuickTrackConstructionRenderer.render(event, buffers, quick.draft(), quick.preview(),
                        quick.draggingControls(), quick.draggedSide());
                return;
            }
            var draft = state.draft();
            boolean invalid = draft.end() != null && state.previewFeedback() != Feedback.READY;
            Vec3 camera = event.getCamera().getPosition();
            var stations = new ArrayList<TotalStationRenderer.Placement>(2);
            stations.add(TotalStationRenderer.placement(draft.start().position(), state.stationDirection(true)));
            if (draft.end() != null) {
                stations.add(TotalStationRenderer.placement(draft.end().position(), state.stationDirection(false)));
            }
            TotalStationRenderer.render(TotalStationRenderer.Variant.TRACK, stations, camera, buffers);
            var lines = buffers.getBuffer(TrackRenderTypes.PREVIEW);
            int color = invalid ? INVALID : RAIL_GREEN;
            for (var station : stations) TotalStationRenderer.beam(station, camera, lines, color);
            var wireframe = state.wireframe();
            if (wireframe != null) {
                wireframe.render(lines, camera, RAIL_GREEN, WHITE);
                for (var edge : state.outline()) edge.render(lines, camera, WHITE);
            } else if (draft.end() != null) {
                line(lines, draft.start().position(), draft.end().position(), camera, color);
            }
            if (draft.end() != null && (state.startCurve() != null || state.endCurve() != null)) {
                handle(lines, draft.start().position(),
                        TrackPlacementGeometry.control(draft.start().position(), draft.end().position(), state.startCurve(),
                                state.endCurve(), true, draft.startHorizontalDirected(), draft.endHorizontalDirected()), camera);
                handle(lines, draft.end().position(),
                        TrackPlacementGeometry.control(draft.start().position(), draft.end().position(), state.startCurve(),
                                state.endCurve(), false, draft.startHorizontalDirected(), draft.endHorizontalDirected()), camera);
            } else if (draft.end() == null && state.startCurve() != null) {
                var p = draft.start().position();
                var curve = state.startCurve();
                double angle = Math.toRadians(curve.angle());
                handle(lines, p, new TrackPoint(p.x() - Math.sin(angle) * curve.length(),
                        p.z() + Math.cos(angle) * curve.length()), camera);
            }
            verticalHandles(lines, state, camera);
            buffers.endBatch(TrackRenderTypes.PREVIEW);
        } finally {
            modelView.popMatrix();
            RenderSystem.applyModelViewMatrix();
            RenderSystem.setShader(() -> previousShader);
            RenderSystem.setShaderColor(previousColor[0], previousColor[1], previousColor[2], previousColor[3]);
        }
    }

    private static void handle(VertexConsumer lines, TrackVector node, TrackPoint control, Vec3 camera) {
        TrackVector point = new TrackVector(control.x(), node.y(), control.z());
        line(lines, node, point, camera, 0xFF33B2FF);
        marker(lines, point, camera, 0.2f, 0.7f, 1, 0.12);
    }

    private static void verticalHandles(VertexConsumer lines, ClientTrackConstruction state, Vec3 camera) {
        var draft = state.draft();
        var start = state.previewVertical(true);
        var end = state.previewVertical(false);
        if (start == null && end == null) return;
        if (draft.end() == null) {
            if (start == null) return;
            var node = draft.start().position();
            var tangent = state.endpointTangent(true, start.referenceYaw());
            var point = new TrackVector(node.x() + tangent.x() * start.length(),
                    node.y() + start.gradeAlong(tangent) / 1000 * start.length(), node.z() + tangent.z() * start.length());
            verticalHandle(lines, node, point, camera);
            return;
        }
        try {
            var horizontal = state.horizontalGeometry();
            if (horizontal == null) return;
            var controls = TrackPlacementGeometry.verticalControls(horizontal, draft.start().position().y(),
                    draft.end().position().y(), start, end);
            verticalHandle(lines, draft.start().position(), VerticalTrackGeometry.controlPosition(horizontal, controls.get(0)), camera);
            verticalHandle(lines, draft.end().position(), VerticalTrackGeometry.controlPosition(horizontal, controls.get(1)), camera);
        } catch (IllegalArgumentException exception) {
            // Keep endpoint markers and the horizontal handles visible for invalid drafts.
        }
    }

    private static void verticalHandle(VertexConsumer lines, TrackVector node, TrackVector point, Vec3 camera) {
        line(lines, node, point, camera, 0xFFFF59FF);
        marker(lines, point, camera, 1, 0.35f, 1, 0.12);
    }

    private static void marker(VertexConsumer lines, TrackVector p, Vec3 camera, float red, float green, float blue, double radius) {
        double x = p.x() - camera.x, y = p.y() - camera.y, z = p.z() - camera.z;
        LevelRenderer.renderLineBox(new PoseStack(), lines, x - radius, y - radius, z - radius,
                x + radius, y + radius, z + radius, red, green, blue, 1);
    }
}
