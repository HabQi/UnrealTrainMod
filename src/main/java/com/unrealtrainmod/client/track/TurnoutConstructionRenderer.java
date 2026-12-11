/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.track;

import static com.unrealtrainmod.client.track.TrackConstructionLines.WHITE;
import static com.unrealtrainmod.client.track.TrackConstructionLines.line;

import com.unrealtrainmod.client.compat.iris.IrisCompat;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.PoseStack;
import com.unrealtrainmod.network.payload.TrackConstructionPayload.Feedback;
import com.unrealtrainmod.track.construction.TrackConstructionType;
import com.unrealtrainmod.track.geometry.BezierTrackGeometry;
import com.unrealtrainmod.track.geometry.TrackPose;
import com.unrealtrainmod.track.geometry.TrackVector;
import com.unrealtrainmod.track.mesh.NativeDoubleSlipSolver;
import java.util.ArrayList;
import java.util.Locale;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.network.chat.Component;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;

/** Construction paths, union footprint and station annotations; no rail model preparation. */
public final class TurnoutConstructionRenderer {
    private static final int RAIL_BLUE = 0xFF3388FF;

    private TurnoutConstructionRenderer() {}

    public static void render(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_SOLID_BLOCKS
                || IrisCompat.shadowPass()) return;
        var state = ClientTurnoutConstruction.INSTANCE;
        var draft = state.draft(); var geometry = state.geometry();
        if (!state.isActive()) return;
        var feedback = state.previewFeedback();
        int color = feedback == Feedback.READY ? 0xFF50E070
                : ClientTurnoutConstruction.inProgress(feedback) ? 0xFFFFCC55 : 0xFFFF5555;
        var previousShader = RenderSystem.getShader();
        float[] previousColor = RenderSystem.getShaderColor().clone();
        var view = RenderSystem.getModelViewStack();
        view.pushMatrix(); view.set(event.getModelViewMatrix()); RenderSystem.applyModelViewMatrix();
        try (var bytes = new ByteBufferBuilder(4096)) {
            RenderSystem.setShaderColor(1, 1, 1, 1);
            var buffers = MultiBufferSource.immediate(bytes);
            var camera = event.getCamera().getPosition();
            var stations = new ArrayList<TotalStationRenderer.Placement>(draft.points().size());
            for (int i = 0; i < draft.points().size(); i++) {
                var station = TotalStationRenderer.placement(draft.points().get(i).position(), state.stationDirection(i));
                stations.add(station);
            }
            TotalStationRenderer.render(stations, camera, buffers);
            var lines = buffers.getBuffer(TrackRenderTypes.PREVIEW);
            for (var station : stations) TotalStationRenderer.beam(station, camera, lines, color);
            for (var path : state.wireframes()) path.render(lines, camera, RAIL_BLUE, WHITE);
            for (var edge : state.outline()) edge.render(lines, camera, WHITE);
            if (geometry != null) for (var parts : geometry.paths().values()) {
                for (var part : parts) {
                    if (part instanceof BezierTrackGeometry bezier) {
                        var start = part.sample(0).position(); var end = part.sample(part.getLength()).position();
                        line(lines, start, new TrackVector(bezier.control1().x(), start.y(), bezier.control1().z()), camera, 0xFF70C8FF);
                        line(lines, end, new TrackVector(bezier.control2().x(), end.y(), bezier.control2().z()), camera, 0xFF70C8FF);
                    }
                }
                if (draft.kind() == TrackConstructionType.DOUBLE_SLIP && parts.size() == 3) {
                    // The inner working edge meets both acute diamond vertices at the bend's ends.
                    double railOffset = NativeDoubleSlipSolver.workingOffset(draft.gauge());
                    double innerOffset = -Math.signum(parts.get(1).sample(parts.get(1).getLength() / 2).curvature()) * railOffset;
                    double half = 0.15 * draft.gauge() / 1.435;
                    for (int i = 0; i <= 1; i++) {
                        var pose = parts.get(i).sample(parts.get(i).getLength());
                        line(lines, offset(pose, -railOffset), offset(pose, railOffset), camera, 0xFF70C8FF);
                        var contact = offset(pose, innerOffset);
                        line(lines, new TrackVector(contact.x() - pose.tangent().x() * half, contact.y(), contact.z() - pose.tangent().z() * half),
                                new TrackVector(contact.x() + pose.tangent().x() * half, contact.y(), contact.z() + pose.tangent().z() * half), camera, 0xFF70C8FF);
                    }
                }
            }
            buffers.endBatch(TrackRenderTypes.PREVIEW);
            var font = Minecraft.getInstance().font;
            for (int i = 0; i < draft.points().size(); i++) {
                String name = draft.ordered() ? String.valueOf((char) ('A' + i)) : Integer.toString(i + 1);
                var point = draft.points().get(i).position();
                var pose = new PoseStack();
                pose.translate(point.x() - camera.x, point.y() - camera.y + 1.5, point.z() - camera.z);
                pose.mulPose(event.getCamera().rotation()); pose.scale(0.025f, -0.025f, 0.025f);
                var port = geometry == null ? null : geometry.ports().get(name);
                double direction = port == null ? 0 : ((port.outwardYaw() % 360) + 540) % 360 - 180;
                String label = port == null ? name : String.format(Locale.ROOT, "%s  %.1f°", name, direction);
                if (i == 0 && (feedback == Feedback.NATIVE_FROG || feedback == Feedback.NATIVE_SPACE
                        || feedback == Feedback.NATIVE_DIAMOND_INTERSECTION
                        || feedback == Feedback.NATIVE_DIAMOND_ANGLE || feedback == Feedback.NATIVE_DIAMOND_SPACE
                        || feedback == Feedback.NATIVE_SCISSORS_INTERSECTION
                        || feedback == Feedback.NATIVE_SCISSORS_ANGLE || feedback == Feedback.NATIVE_SCISSORS_SPACE
                        || feedback == Feedback.MODEL_UNSUPPORTED || feedback == Feedback.MISSING_MODEL
                        || feedback == Feedback.NATIVE_DOUBLE_SLIP_INTERSECTION
                        || feedback == Feedback.NATIVE_DOUBLE_SLIP_ANGLE || feedback == Feedback.NATIVE_DOUBLE_SLIP_SPACE
                        || feedback == Feedback.NATIVE_CROSSOVER_SOLVING || feedback == Feedback.NATIVE_CROSSOVER_NO_SOLUTION)) {
                    label += " " + Component.translatable(feedback.translationKey()).getString();
                }
                if (draft.ordered() && draft.kind() != TrackConstructionType.SIMPLE_TURNOUT) {
                    label += " " + Component.translatable("item.unrealtrainmod.turnout_builder." + (i < 2 ? "line_one" : "line_two")).getString();
                } else if (draft.ordered() && i > 0) {
                    label += " " + Component.translatable("commands.unrealtrainmod.turnout." + (i == 1 ? "line_one" : "line_two")).getString();
                }
                font.drawInBatch(label, -font.width(label) / 2f, 0, color, true, pose.last().pose(),
                        buffers, Font.DisplayMode.NORMAL, 0x80000000, 0xF000F0);
            }
            buffers.endBatch();
        } finally {
            view.popMatrix(); RenderSystem.applyModelViewMatrix(); RenderSystem.setShader(() -> previousShader);
            RenderSystem.setShaderColor(previousColor[0], previousColor[1], previousColor[2], previousColor[3]);
        }
    }
    private static TrackVector offset(TrackPose pose, double side) {
        return new TrackVector(pose.position().x() + pose.lateral().x() * side, pose.position().y() + 0.015,
                pose.position().z() + pose.lateral().z() * side);
    }
}
