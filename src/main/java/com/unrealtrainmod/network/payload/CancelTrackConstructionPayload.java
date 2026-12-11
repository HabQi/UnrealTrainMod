/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.network.payload;

import com.unrealtrainmod.UnrealTrainMod;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

public record CancelTrackConstructionPayload() implements CustomPacketPayload {
    public static final CancelTrackConstructionPayload INSTANCE = new CancelTrackConstructionPayload();
    public static final Type<CancelTrackConstructionPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(UnrealTrainMod.MODID, "cancel_track_construction"));
    public static final StreamCodec<RegistryFriendlyByteBuf, CancelTrackConstructionPayload> STREAM_CODEC =
            StreamCodec.unit(INSTANCE);

    @Override public Type<CancelTrackConstructionPayload> type() { return TYPE; }
}
