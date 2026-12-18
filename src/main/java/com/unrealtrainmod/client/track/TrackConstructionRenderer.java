/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.track;

import static com.unrealtrainmod.client.track.TrackConstructionLines.WHITE;
import static com.unrealtrainmod.client.track.TrackConstructionLines.line;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.unrealtrainmod.client.compat.iris.IrisCompat;
import com.unrealtrainmod.network.payload.TrackConstructionPayload.Feedback;
import com.unrealtrainmod.network.payload.TrackEndpointHintsPayload.Tool;
import java.util.ArrayList;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;

/** Immediate construction instruments and lines, separate from the formal track cache. */
public final class TrackConstructionRenderer {
    private static final int RAIL_GREEN = 0xFF33FF33;
    private static final int INVALID = 0xFFFF3333;

    private TrackConstructionRenderer() {}

    public static void render(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_SOLID_BLOCKS || IrisCompat.shadowPass()) return;
        var state = ClientTrackConstruction.INSTANCE;
        var quick = ClientQuickTrackConstruction.INSTANCE;
        boolean showQuick = quick.isActive();
        var endpoints = ClientTrackCache.INSTANCE.endpoints;
        Tool tool = endpoints.activeTool();
        boolean showEndpoints = tool != Tool.OFF;
        boolean showDraft = state.isActive();
        if (!showQuick && !showDraft && !showEndpoints) return;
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
            Vec3 camera = event.getCamera().getPosition();
            if (!showDraft) {
                endpoints.render(buffers.getBuffer(TrackRenderTypes.PREVIEW), camera, tool);
                buffers.endBatch(TrackRenderTypes.PREVIEW);
                return;
            }
            var draft = state.draft();
            boolean invalid = draft.end() != null && state.previewFeedback() != Feedback.READY;
            var stations = new ArrayList<TotalStationRenderer.Placement>(2);
            stations.add(TotalStationRenderer.placement(draft.start().position(), state.stationDirection(true)));
            if (draft.end() != null) {
                stations.add(TotalStationRenderer.placement(draft.end().position(), state.stationDirection(false)));
            }
            TotalStationRenderer.render(TotalStationRenderer.Variant.TRACK, stations, camera, buffers);
            var lines = buffers.getBuffer(TrackRenderTypes.PREVIEW);
            int color = invalid ? INVALID : RAIL_GREEN;
            // A profile handle draws the beam and its tip together in the handle pass.
            for (int i = 0; i < stations.size(); i++) {
                if (state.profileHandle(i == 0) == null) TotalStationRenderer.beam(stations.get(i), camera, lines, color);
            }
            var wireframe = state.wireframe();
            if (wireframe != null) {
                wireframe.render(lines, camera, color, WHITE);
            } else if (draft.end() != null) {
                line(lines, draft.start().position(), draft.end().position(), camera, color);
            }
            if (showEndpoints) endpoints.render(lines, camera, tool);
            buffers.endBatch(TrackRenderTypes.PREVIEW);
            WrenchHandles.render(buffers, camera, false);
        } finally {
            modelView.popMatrix();
            RenderSystem.applyModelViewMatrix();
            RenderSystem.setShader(() -> previousShader);
            RenderSystem.setShaderColor(previousColor[0], previousColor[1], previousColor[2], previousColor[3]);
        }
    }
}
