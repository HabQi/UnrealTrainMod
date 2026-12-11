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

public record TurnoutSettingsResultPayload(UUID requestId, Result result) implements CustomPacketPayload {
    public enum Result { SUCCESS, INVALID_ITEM, NO_PERMISSION, ALTERNATE_UNAVAILABLE }

    public static final Type<TurnoutSettingsResultPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(UnrealTrainMod.MODID, "turnout_settings_result"));
    public static final StreamCodec<RegistryFriendlyByteBuf, TurnoutSettingsResultPayload> STREAM_CODEC = StreamCodec.of(
            (buffer, payload) -> {
                buffer.writeUUID(payload.requestId());
                buffer.writeEnum(payload.result());
            }, buffer -> new TurnoutSettingsResultPayload(buffer.readUUID(), buffer.readEnum(Result.class)));

    @Override public Type<TurnoutSettingsResultPayload> type() { return TYPE; }
}
