/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.network.payload;

import com.unrealtrainmod.UnrealTrainMod;
import com.unrealtrainmod.train.TrainConsist.StopReason;
import java.util.UUID;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

public record ModelSelectionResultPayload(UUID requestId, Result result, StopReason trainFailure) implements CustomPacketPayload {
    public enum Result { SUCCESS, INVALID_ITEM, UNKNOWN_MODEL, NO_PERMISSION, WRONG_TURNOUT_TYPE, INVALID_TARGET, TRAIN_STATE }

    public ModelSelectionResultPayload(UUID requestId, Result result) {
        this(requestId, result, null);
    }

    public static final Type<ModelSelectionResultPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(UnrealTrainMod.MODID, "model_selection_result"));
    public static final StreamCodec<RegistryFriendlyByteBuf, ModelSelectionResultPayload> STREAM_CODEC = StreamCodec.of(
            (buffer, payload) -> {
                buffer.writeUUID(payload.requestId());
                buffer.writeEnum(payload.result());
                if (payload.result() == Result.TRAIN_STATE) buffer.writeEnum(payload.trainFailure());
            },
            buffer -> {
                var request = buffer.readUUID();
                var result = buffer.readEnum(Result.class);
                return new ModelSelectionResultPayload(request, result,
                        result == Result.TRAIN_STATE ? buffer.readEnum(StopReason.class) : null);
            });

    @Override public Type<ModelSelectionResultPayload> type() { return TYPE; }
}
