/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.network.payload;

import com.unrealtrainmod.UnrealTrainMod;
import com.unrealtrainmod.network.payload.TrackConstructionPayload.Feedback;
import com.unrealtrainmod.track.TrackGeometryDefinition;
import com.unrealtrainmod.track.TrackPlacementEndpoint;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

public record QuickTrackDraftPayload(ResourceLocation dimension, UUID revision, UUID selected,
        List<Anchor> anchors, List<Span> spans, double gauge, double length, Feedback feedback) implements CustomPacketPayload {
    public static final int MAX_ANCHORS = 32;
    public static final UUID EMPTY_REVISION = new UUID(0, 0);

    public record Anchor(UUID id, TrackPlacementEndpoint endpoint) {}
    public record Span(TrackGeometryDefinition geometry, Feedback status) {}

    public static final Type<QuickTrackDraftPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(UnrealTrainMod.MODID, "quick_track_draft"));
    public static final StreamCodec<RegistryFriendlyByteBuf, QuickTrackDraftPayload> STREAM_CODEC =
            StreamCodec.of(QuickTrackDraftPayload::write, QuickTrackDraftPayload::read);

    private static void write(RegistryFriendlyByteBuf buffer, QuickTrackDraftPayload payload) {
        buffer.writeResourceLocation(payload.dimension());
        buffer.writeUUID(payload.revision());
        buffer.writeBoolean(payload.selected() != null);
        if (payload.selected() != null) buffer.writeUUID(payload.selected());
        buffer.writeDouble(payload.gauge());
        buffer.writeDouble(payload.length());
        buffer.writeEnum(payload.feedback());
        buffer.writeVarInt(payload.anchors().size());
        for (var anchor : payload.anchors()) {
            buffer.writeUUID(anchor.id());
            TrackConstructionPayload.writeEndpoint(buffer, anchor.endpoint());
        }
        for (var span : payload.spans()) {
            buffer.writeEnum(span.status());
            buffer.writeBoolean(span.geometry() != null);
            if (span.geometry() != null) TrackPayloadCodec.writeGeometry(buffer, span.geometry());
        }
    }

    private static QuickTrackDraftPayload read(RegistryFriendlyByteBuf buffer) {
        var dimension = buffer.readResourceLocation();
        var revision = buffer.readUUID();
        var selected = buffer.readBoolean() ? buffer.readUUID() : null;
        double gauge = buffer.readDouble(), length = buffer.readDouble();
        var feedback = buffer.readEnum(Feedback.class);
        int size = buffer.readVarInt();
        if (size < 0 || size > MAX_ANCHORS) throw new IllegalArgumentException("Invalid quick track anchor count");
        var anchors = new ArrayList<Anchor>(size);
        for (int i = 0; i < size; i++) {
            anchors.add(new Anchor(buffer.readUUID(), Objects.requireNonNull(TrackConstructionPayload.readEndpoint(buffer))));
        }
        var spans = new ArrayList<Span>();
        for (int i = 1; i < size; i++) {
            var status = buffer.readEnum(Feedback.class);
            spans.add(new Span(buffer.readBoolean() ? TrackPayloadCodec.readGeometry(buffer) : null, status));
        }
        return new QuickTrackDraftPayload(dimension, revision, selected, List.copyOf(anchors), List.copyOf(spans),
                gauge, length, feedback);
    }

    @Override public Type<QuickTrackDraftPayload> type() { return TYPE; }
}
