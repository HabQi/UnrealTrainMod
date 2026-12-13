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

public record ChangeTrainModelPayload(UUID requestId, UUID vehicleId, ResourceLocation originalModel,
                                      ResourceLocation modelId, String livery) implements CustomPacketPayload {
    public static final Type<ChangeTrainModelPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(UnrealTrainMod.MODID, "change_train_model"));
    public static final StreamCodec<RegistryFriendlyByteBuf, ChangeTrainModelPayload> STREAM_CODEC = StreamCodec.of(
            (buffer, payload) -> {
                buffer.writeUUID(payload.requestId());
                buffer.writeUUID(payload.vehicleId());
                buffer.writeResourceLocation(payload.originalModel());
                buffer.writeResourceLocation(payload.modelId());
                buffer.writeUtf(payload.livery(), 256);
            },
            buffer -> new ChangeTrainModelPayload(buffer.readUUID(), buffer.readUUID(),
                    buffer.readResourceLocation(), buffer.readResourceLocation(), buffer.readUtf(256)));

    @Override public Type<ChangeTrainModelPayload> type() { return TYPE; }
}
