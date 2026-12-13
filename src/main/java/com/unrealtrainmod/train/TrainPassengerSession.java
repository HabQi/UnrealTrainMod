/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.train;

import com.unrealtrainmod.entity.TrainEntity;
import com.unrealtrainmod.network.payload.TrainWalkInputPayload;
import com.unrealtrainmod.registry.ModAttachments;
import java.util.ArrayDeque;
import java.util.UUID;
import net.minecraft.server.level.ServerPlayer;

/** One rider's walking session. Driver controls belong to a separate session. */
final class TrainPassengerSession {
    final ServerPlayer player;
    final UUID session;
    final UUID vehicle;
    private final String modelId;
    final TrainWalkRole role;
    double localX;
    final double floorY;
    double localZ;
    long acceptedSequence;
    long appliedSequence;
    final ArrayDeque<TrainWalkInputPayload> inputs = new ArrayDeque<>();
    PassengerPose pose = PassengerPose.STANDING;
    boolean lyingReversed;
    private final int[] heightSteps = new int[PassengerPose.values().length];
    /** Set while vanilla is still choosing the dismount position, so the personal local point remains readable. */
    boolean exiting;

    TrainPassengerSession(ServerPlayer player, UUID session, TrainEntity train, double localX, double floorY, double localZ,
                          TrainWalkRole role) {
        this.player = player;
        this.session = session;
        this.vehicle = train.getUUID();
        this.modelId = train.getModelId().toString();
        this.role = role;
        this.localX = localX;
        this.floorY = floorY;
        this.localZ = localZ;
        heightSteps[PassengerPose.LYING.ordinal()] = PassengerPose.LYING_MIN_HEIGHT_STEP;
        var heights = player.getExistingDataOrNull(ModAttachments.RIDER_HEIGHTS);
        if (heights != null) {
            var saved = heights.getCompound(modelId);
            heightSteps[PassengerPose.STANDING.ordinal()] = PassengerPose.STANDING.clampHeightStep(saved.getInt("standing"));
            heightSteps[PassengerPose.SITTING.ordinal()] = PassengerPose.SITTING.clampHeightStep(saved.getInt("sitting"));
        }
    }

    int heightStep() {
        return heightSteps[pose.ordinal()];
    }

    void adjustHeight(int delta) {
        int current = heightStep();
        int next = pose.clampHeightStep(current + delta);
        if (next == current) return;
        heightSteps[pose.ordinal()] = next;
        if (pose == PassengerPose.LYING) return;

        var heights = player.getData(ModAttachments.RIDER_HEIGHTS);
        int standing = heightSteps[PassengerPose.STANDING.ordinal()];
        int sitting = heightSteps[PassengerPose.SITTING.ordinal()];
        if (standing == 0 && sitting == 0) {
            heights.remove(modelId);
            return;
        }
        var saved = heights.getCompound(modelId);
        saved.putInt("standing", standing);
        saved.putInt("sitting", sitting);
        heights.put(modelId, saved);
    }
}
