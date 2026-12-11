/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.network.payload;

import com.unrealtrainmod.UnrealTrainMod;
import com.unrealtrainmod.track.construction.QuickTrackGeometry.Side;
import java.util.UUID;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

public record EditQuickTrackPayload(ResourceLocation dimension, UUID revision, Action action, UUID selected,
        float pitch, float yaw, HandleEdit handle) implements CustomPacketPayload {
    public enum Action { AIM, DELETE, UNDO, HANDLE, REFRESH }
    public record HandleEdit(Side side, double yaw, double length) {}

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
                } else if (payload.action() == Action.HANDLE) {
                    buffer.writeEnum(payload.handle().side());
                    buffer.writeDouble(payload.handle().yaw());
                    buffer.writeDouble(payload.handle().length());
                }
            }, buffer -> {
                var dimension = buffer.readResourceLocation();
                var revision = buffer.readUUID();
                var action = buffer.readEnum(Action.class);
                var selected = buffer.readBoolean() ? buffer.readUUID() : null;
                return new EditQuickTrackPayload(dimension, revision, action, selected,
                        action == Action.AIM ? buffer.readFloat() : 0,
                        action == Action.AIM ? buffer.readFloat() : 0,
                        action == Action.HANDLE ? new HandleEdit(buffer.readEnum(Side.class),
                                buffer.readDouble(), buffer.readDouble()) : null);
            });

    @Override public Type<EditQuickTrackPayload> type() { return TYPE; }
}
