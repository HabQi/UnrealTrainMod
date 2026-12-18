/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.network.payload;

import com.unrealtrainmod.UnrealTrainMod;
import com.unrealtrainmod.track.TrackPlacementEndpoint;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/** Eligibility bits use the stable node order of the last snapshot of each chunk. */
public record TrackEndpointHintsPayload(ResourceLocation dimension, Tool tool, List<Change> changes)
        implements CustomPacketPayload {
    public enum Tool { OFF, TRACK, TURNOUT }
    public enum Update { REPLACE, APPEND, ELIGIBILITY }
    public enum Kind { HIDDEN, TRACK, TURNOUT }
    public record Hint(TrackPlacementEndpoint point, Kind kind) {}
    public record Change(long chunk, Update update, List<Hint> hints, BitSet selectable) {
        public Change {
            hints = List.copyOf(hints);
            selectable = (BitSet)selectable.clone();
        }
    }

    public static final int MAX_HINTS = 512;
    public static final int MAX_CHANGES = 64;
    public static final Type<TrackEndpointHintsPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(UnrealTrainMod.MODID, "track_endpoint_hints"));
    public static final StreamCodec<RegistryFriendlyByteBuf, TrackEndpointHintsPayload> STREAM_CODEC = StreamCodec.of(
            (buffer, payload) -> {
                buffer.writeResourceLocation(payload.dimension());
                buffer.writeEnum(payload.tool());
                buffer.writeVarInt(payload.changes().size());
                for (var change : payload.changes()) {
                    buffer.writeLong(change.chunk());
                    buffer.writeEnum(change.update());
                    if (change.update() != Update.APPEND) buffer.writeBitSet(change.selectable());
                    if (change.update() == Update.ELIGIBILITY) continue;
                    buffer.writeVarInt(change.hints().size());
                    for (var hint : change.hints()) {
                        buffer.writeUUID(hint.point().nodeId());
                        TrackPayloadCodec.writeVector(buffer, hint.point().position());
                        buffer.writeEnum(hint.kind());
                    }
                }
            }, TrackEndpointHintsPayload::read);

    public TrackEndpointHintsPayload {
        changes = List.copyOf(changes);
    }

    private static TrackEndpointHintsPayload read(RegistryFriendlyByteBuf buffer) {
        var dimension = buffer.readResourceLocation();
        var tool = buffer.readEnum(Tool.class);
        int size = buffer.readVarInt();
        if (size < 0 || size > MAX_CHANGES) throw new IllegalArgumentException("Invalid endpoint update count");
        var changes = new ArrayList<Change>(size);
        int remaining = MAX_HINTS;
        for (int i = 0; i < size; i++) {
            long chunk = buffer.readLong();
            var update = buffer.readEnum(Update.class);
            var selectable = update == Update.APPEND ? new BitSet() : buffer.readBitSet();
            int count = update == Update.ELIGIBILITY ? 0 : buffer.readVarInt();
            if (count < 0 || count > remaining) throw new IllegalArgumentException("Invalid endpoint hint count");
            remaining -= count;
            var hints = new ArrayList<Hint>(count);
            for (int j = 0; j < count; j++) {
                var point = new TrackPlacementEndpoint(buffer.readUUID(), TrackPayloadCodec.readVector(buffer));
                hints.add(new Hint(point, buffer.readEnum(Kind.class)));
            }
            changes.add(new Change(chunk, update, hints, selectable));
        }
        return new TrackEndpointHintsPayload(dimension, tool, changes);
    }

    @Override public Type<TrackEndpointHintsPayload> type() { return TYPE; }
}
