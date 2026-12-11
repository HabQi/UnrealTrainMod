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

public record EditQuickTrackPayload(ResourceLocation dimension, UUID revision, Action action, UUID selected,
        float pitch, float yaw) implements CustomPacketPayload {
    public enum Action { AIM, DELETE, UNDO }

    public static final Type<EditQuickTrackPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(UnrealTrainMod.MODID, "edit_quick_track"));
    public static final StreamCodec<RegistryFriendlyByteBuf, EditQuickTrackPayload> STREAM_CODEC = StreamCodec.of(
            (buffer, payload) -> {
                buffer.writeResourceLocation(payload.dimension());
                buffer.writeUUID(payload.revision());
                buffer.writeEnum(payload.action());
                buffer.writeBoolean(payload.selected() != null);
                if (payload.selected() != null) buffer.writeUUID(payload.selected());
                if (payload.action() == Action.AIM) {
                    buffer.writeFloat(payload.pitch());
                    buffer.writeFloat(payload.yaw());
                }
            }, buffer -> {
                var dimension = buffer.readResourceLocation();
                var revision = buffer.readUUID();
                var action = buffer.readEnum(Action.class);
                var selected = buffer.readBoolean() ? buffer.readUUID() : null;
                return new EditQuickTrackPayload(dimension, revision, action, selected,
                        action == Action.AIM ? buffer.readFloat() : 0,
                        action == Action.AIM ? buffer.readFloat() : 0);
            });

    @Override public Type<EditQuickTrackPayload> type() { return TYPE; }
}
