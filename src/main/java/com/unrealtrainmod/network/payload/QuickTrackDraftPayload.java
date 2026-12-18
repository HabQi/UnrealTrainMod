/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.network.payload;

import com.unrealtrainmod.UnrealTrainMod;
import com.unrealtrainmod.blueprint.BlueprintPlacementPlan;
import com.unrealtrainmod.network.payload.TrackConstructionPayload.Feedback;
import com.unrealtrainmod.track.TrackGeometryDefinition;
import com.unrealtrainmod.track.TrackPlacementEndpoint;
import com.unrealtrainmod.track.construction.QuickTrackGeometry.Controls;
import com.unrealtrainmod.track.geometry.TrackVector;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

public record QuickTrackDraftPayload(ResourceLocation dimension, UUID revision, Tool tool, UUID selected,
        List<Anchor> anchors, List<Span> spans, double gauge, double length, double startGrade, double endGrade,
        Feedback status, Feedback feedback, BlueprintPreview blueprint) implements CustomPacketPayload {
    public static final int MAX_ANCHORS = 32;
    public static final int MAX_BLUEPRINT_PIECES = 2048;
    public static final UUID EMPTY_REVISION = new UUID(0, 0);

    public record Tool(int slot, Integer blueprintHash, ResourceLocation model) {}
    public record Anchor(UUID id, TrackPlacementEndpoint endpoint, Controls controls) {}
    public record Span(TrackGeometryDefinition geometry, Feedback status) {}
    public record Piece(double gauge, TrackVector start, TrackVector end, TrackGeometryDefinition geometry, boolean valid) {}
    public record BlueprintPreview(double spacing, boolean startB, List<Piece> pieces, int nodes, int wires, String issue) {}

    public static final Type<QuickTrackDraftPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(UnrealTrainMod.MODID, "quick_track_draft"));
    public static final StreamCodec<RegistryFriendlyByteBuf, QuickTrackDraftPayload> STREAM_CODEC =
            StreamCodec.of(QuickTrackDraftPayload::write, QuickTrackDraftPayload::read);

    private static void write(RegistryFriendlyByteBuf buffer, QuickTrackDraftPayload payload) {
        buffer.writeResourceLocation(payload.dimension());
        buffer.writeUUID(payload.revision());
        if (!payload.revision().equals(EMPTY_REVISION)) {
            var tool = payload.tool();
            buffer.writeByte(tool.slot());
            buffer.writeBoolean(tool.blueprintHash() != null);
            if (tool.blueprintHash() != null) buffer.writeInt(tool.blueprintHash());
            else {
                buffer.writeBoolean(tool.model() != null);
                if (tool.model() != null) buffer.writeResourceLocation(tool.model());
            }
        }
        buffer.writeBoolean(payload.selected() != null);
        if (payload.selected() != null) buffer.writeUUID(payload.selected());
        buffer.writeDouble(payload.gauge());
        buffer.writeDouble(payload.length());
        buffer.writeDouble(payload.startGrade());
        buffer.writeDouble(payload.endGrade());
        buffer.writeEnum(payload.status());
        buffer.writeEnum(payload.feedback());
        buffer.writeVarInt(payload.anchors().size());
        for (var anchor : payload.anchors()) {
            buffer.writeUUID(anchor.id());
            TrackConstructionPayload.writeEndpoint(buffer, anchor.endpoint());
            var controls = anchor.controls();
            buffer.writeBoolean(controls != null);
            if (controls != null) {
                buffer.writeDouble(controls.yaw());
                buffer.writeDouble(controls.incoming());
                buffer.writeDouble(controls.outgoing());
                buffer.writeByte((controls.locked() ? 1 : 0) | (controls.manualIn() ? 2 : 0) | (controls.manualOut() ? 4 : 0));
                if (controls.locked()) buffer.writeDouble(controls.curvature());
            }
        }
        for (var span : payload.spans()) {
            buffer.writeEnum(span.status());
            buffer.writeBoolean(span.geometry() != null);
            if (span.geometry() != null) TrackPayloadCodec.writeGeometry(buffer, span.geometry());
        }
        var blueprint = payload.blueprint();
        buffer.writeBoolean(blueprint != null);
        if (blueprint != null) {
            buffer.writeDouble(blueprint.spacing());
            buffer.writeBoolean(blueprint.startB());
            buffer.writeVarInt(blueprint.nodes());
            buffer.writeVarInt(blueprint.wires());
            buffer.writeUtf(blueprint.issue(), 128);
            buffer.writeVarInt(blueprint.pieces().size());
            for (var piece : blueprint.pieces()) {
                buffer.writeDouble(piece.gauge());
                TrackPayloadCodec.writeVector(buffer, piece.start());
                TrackPayloadCodec.writeVector(buffer, piece.end());
                TrackPayloadCodec.writeGeometry(buffer, piece.geometry());
                buffer.writeBoolean(piece.valid());
            }
        }
    }

    private static QuickTrackDraftPayload read(RegistryFriendlyByteBuf buffer) {
        var dimension = buffer.readResourceLocation();
        var revision = buffer.readUUID();
        Tool tool = null;
        if (!revision.equals(EMPTY_REVISION)) {
            int slot = buffer.readUnsignedByte();
            if (buffer.readBoolean()) tool = new Tool(slot, buffer.readInt(), null);
            else tool = new Tool(slot, null, buffer.readBoolean() ? buffer.readResourceLocation() : null);
        }
        var selected = buffer.readBoolean() ? buffer.readUUID() : null;
        double gauge = buffer.readDouble(), length = buffer.readDouble();
        double startGrade = buffer.readDouble(), endGrade = buffer.readDouble();
        var draftStatus = buffer.readEnum(Feedback.class);
        var feedback = buffer.readEnum(Feedback.class);
        int size = buffer.readVarInt();
        if (size < 0 || size > MAX_ANCHORS) throw new IllegalArgumentException("Invalid quick track anchor count");
        var anchors = new ArrayList<Anchor>(size);
        for (int i = 0; i < size; i++) {
            var id = buffer.readUUID();
            var endpoint = Objects.requireNonNull(TrackConstructionPayload.readEndpoint(buffer));
            Controls controls = null;
            if (buffer.readBoolean()) {
                double yaw = buffer.readDouble(), incoming = buffer.readDouble(), outgoing = buffer.readDouble();
                int flags = buffer.readUnsignedByte();
                boolean locked = (flags & 1) != 0;
                controls = new Controls(yaw, incoming, outgoing, locked, (flags & 2) != 0, (flags & 4) != 0,
                        locked ? buffer.readDouble() : Double.NaN);
            }
            anchors.add(new Anchor(id, endpoint, controls));
        }
        var spans = new ArrayList<Span>();
        for (int i = 1; i < size; i++) {
            var spanStatus = buffer.readEnum(Feedback.class);
            spans.add(new Span(buffer.readBoolean() ? TrackPayloadCodec.readGeometry(buffer) : null, spanStatus));
        }
        BlueprintPreview blueprint = null;
        if (buffer.readBoolean()) {
            double spacing = buffer.readDouble();
            boolean startB = buffer.readBoolean();
            int nodes = buffer.readVarInt(), wires = buffer.readVarInt();
            String issue = buffer.readUtf(128);
            int count = buffer.readVarInt();
            if (nodes < 0 || wires < 0 || nodes > BlueprintPlacementPlan.MAX_OBJECTS
                    || wires > BlueprintPlacementPlan.MAX_OBJECTS - nodes || count < 0 || count > MAX_BLUEPRINT_PIECES) {
                throw new IllegalArgumentException("Invalid quick blueprint preview size");
            }
            var pieces = new ArrayList<Piece>(count);
            for (int i = 0; i < count; i++) {
                pieces.add(new Piece(buffer.readDouble(), TrackPayloadCodec.readVector(buffer), TrackPayloadCodec.readVector(buffer),
                        TrackPayloadCodec.readGeometry(buffer), buffer.readBoolean()));
            }
            blueprint = new BlueprintPreview(spacing, startB, List.copyOf(pieces), nodes, wires, issue);
        }
        return new QuickTrackDraftPayload(dimension, revision, tool, selected, List.copyOf(anchors), List.copyOf(spans),
                gauge, length, startGrade, endGrade, draftStatus, feedback, blueprint);
    }

    @Override public Type<QuickTrackDraftPayload> type() { return TYPE; }
}
