/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.network.payload;

import com.unrealtrainmod.UnrealTrainMod;
import java.util.UUID;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

public record ConfirmQuickTrackPayload(ResourceLocation dimension, UUID revision) implements CustomPacketPayload {
    public static final Type<ConfirmQuickTrackPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(UnrealTrainMod.MODID, "confirm_quick_track"));
    public static final StreamCodec<RegistryFriendlyByteBuf, ConfirmQuickTrackPayload> STREAM_CODEC = StreamCodec.of(
            (buffer, payload) -> {
                buffer.writeResourceLocation(payload.dimension());
                buffer.writeUUID(payload.revision());
            }, buffer -> new ConfirmQuickTrackPayload(buffer.readResourceLocation(), buffer.readUUID()));

    @Override public Type<ConfirmQuickTrackPayload> type() { return TYPE; }
}
