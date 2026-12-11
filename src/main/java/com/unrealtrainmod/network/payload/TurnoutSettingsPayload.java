/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.network.payload;

import com.unrealtrainmod.UnrealTrainMod;
import com.unrealtrainmod.track.construction.TrackConstructionType;
import java.util.UUID;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

public record TurnoutSettingsPayload(UUID requestId, ResourceLocation dimension, int hotbarSlot,
        TrackConstructionType kind, UUID alternateRevision) implements CustomPacketPayload {
    public static final Type<TurnoutSettingsPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(UnrealTrainMod.MODID, "turnout_settings"));
    public static final StreamCodec<RegistryFriendlyByteBuf, TurnoutSettingsPayload> STREAM_CODEC = StreamCodec.of(
            (buffer, payload) -> {
                buffer.writeUUID(payload.requestId());
                buffer.writeResourceLocation(payload.dimension());
                buffer.writeVarInt(payload.hotbarSlot());
                buffer.writeBoolean(payload.kind() != null);
                if (payload.kind() != null) buffer.writeEnum(payload.kind());
                else buffer.writeUUID(payload.alternateRevision());
            }, buffer -> {
                var request = buffer.readUUID();
                var dimension = buffer.readResourceLocation();
                int slot = buffer.readVarInt();
                if (buffer.readBoolean()) return new TurnoutSettingsPayload(request, dimension, slot,
                        buffer.readEnum(TrackConstructionType.class), null);
                return new TurnoutSettingsPayload(request, dimension, slot, null, buffer.readUUID());
            });

    @Override public Type<TurnoutSettingsPayload> type() { return TYPE; }
}
