/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.network.payload;

import com.unrealtrainmod.UnrealTrainMod;
import com.unrealtrainmod.train.PassengerPose;
import java.util.UUID;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/** Select a pose or adjust the sender's current pose for this ride. */
public record TrainPassengerPosePayload(UUID session, PassengerPose pose, Action action)
        implements CustomPacketPayload {
    public enum Action { SET_POSE, RAISE, LOWER, REVERSE_LYING }

    public static final Type<TrainPassengerPosePayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(UnrealTrainMod.MODID, "train_passenger_pose"));
    public static final StreamCodec<RegistryFriendlyByteBuf, TrainPassengerPosePayload> STREAM_CODEC = StreamCodec.of(
            (buffer, value) -> {
                buffer.writeUUID(value.session());
                buffer.writeVarInt(value.pose().ordinal());
                buffer.writeEnum(value.action());
            }, buffer -> new TrainPassengerPosePayload(
                    buffer.readUUID(), PassengerPose.byId(buffer.readVarInt()), buffer.readEnum(Action.class)));

    @Override
    public Type<TrainPassengerPosePayload> type() {
        return TYPE;
    }
}
