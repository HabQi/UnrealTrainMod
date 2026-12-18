/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.train;

import com.unrealtrainmod.UnrealTrainMod;
import com.unrealtrainmod.entity.TrainEntity;
import java.util.List;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.AABB;

/** Transient presentation of a simulated consist, including when all cars are visible. */
final class VirtualTrain {
    TrainMotion.Candidate position;
    List<AABB> areas = List.of();
    final long[] retryAt;
    // Legacy entities are adopted independently as their original chunks become visible.
    int missing;

    VirtualTrain(int size) {
        retryAt = new long[size];
    }

    void update(TrainMotion.Candidate position, List<AABB> areas) {
        this.position = position;
        this.areas = areas;
    }

    TrainEntity createEntity(int index, ServerLevel level, TrainConsist train, TrainSavedData data) {
        var member = train.cars().get(index);
        var entity = UnrealTrainMod.TRAIN.get().create(level);
        if (entity == null) throw new IllegalStateException("Cannot create train entity");
        entity.load(data.snapshot(member.entityId()));
        entity.setDataManaged(true);
        entity.applyVehicleData(data.vehicle(member.entityId()));
        entity.setTrainId(train.id());
        entity.setRailAnchor(member.anchor());
        entity.setRailPose(position.cars().get(index).pose());
        entity.setOldPosAndRot();
        return entity;
    }
}
