/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.registry;

import com.unrealtrainmod.UnrealTrainMod;
import com.unrealtrainmod.track.construction.TrackConstructionType;
import java.util.function.Supplier;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.world.entity.player.Player;
import net.neoforged.neoforge.attachment.AttachmentType;
import net.neoforged.neoforge.registries.DeferredRegister;
import net.neoforged.neoforge.registries.NeoForgeRegistries;

public final class ModAttachments {
    public static final DeferredRegister<AttachmentType<?>> TYPES =
            DeferredRegister.create(NeoForgeRegistries.ATTACHMENT_TYPES, UnrealTrainMod.MODID);
    private static final StreamCodec<RegistryFriendlyByteBuf, TrackConstructionType> TYPE_CODEC =
            StreamCodec.of((buffer, type) -> buffer.writeEnum(type), buffer -> buffer.readEnum(TrackConstructionType.class));
    public static final Supplier<AttachmentType<TrackConstructionType>> TURNOUT_TYPE =
            TYPES.register("turnout_type", () -> AttachmentType.builder(() -> TrackConstructionType.SIMPLE_TURNOUT)
                    .serialize(TrackConstructionType.CODEC).copyOnDeath().sync((holder, viewer) -> holder == viewer, TYPE_CODEC)
                    .build());
    // Only the active posture's height is sent to clients through the passenger state packet.
    public static final Supplier<AttachmentType<CompoundTag>> RIDER_HEIGHTS =
            TYPES.register("rider_heights", () -> AttachmentType.builder(() -> new CompoundTag())
                    .serialize(CompoundTag.CODEC, heights -> !heights.isEmpty()).copyOnDeath().build());

    private ModAttachments() {}

    public static TrackConstructionType chosenTurnoutType(Player player) {
        return player.getExistingData(TURNOUT_TYPE).orElse(null);
    }

    public static TrackConstructionType turnoutType(Player player) {
        return player.getExistingData(TURNOUT_TYPE).orElse(TrackConstructionType.SIMPLE_TURNOUT);
    }
}
