/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.compat.rtm.script;

import com.unrealtrainmod.compat.rtm.RtmScriptProfiles.VehicleOptions;
import com.unrealtrainmod.entity.TrainEntity;
import com.unrealtrainmod.vehicle.VehicleDoor;
import com.unrealtrainmod.vehicle.VehiclePartRole;
import com.unrealtrainmod.vehicle.VehiclePose;

/** Samples native state into one script slot's view without retaining native game objects. */
final class RtmVehicleAdapter {
    private final RtmVehicleView view;
    private final VehiclePartRole role;

    RtmVehicleAdapter(VehiclePartRole role, VehicleOptions options) {
        view = new RtmVehicleView(options);
        this.role = role;
    }

    RtmVehicleView sample(TrainEntity entity, VehiclePose pose, float partialTick, float wheelRotation, int light) {
        if (entity == null) return null;
        var state = entity.runtimeState();
        int notch = RtmTrainState.notch(state);
        int doorState = (entity.isDoorOpen(VehicleDoor.RIGHT) ? 1 : 0)
                | (entity.isDoorOpen(VehicleDoor.LEFT) ? 2 : 0);
        // The tail switch selects RTM's Head_Tail readback, including when the head switch is off.
        int lightMode = entity.isTailLightOn() ? 2 : (entity.isHeadLightOn() ? 1 : 0);
        boolean body = role == VehiclePartRole.BODY;
        view.update(entity.getId(), entity.tickCount, light, (float)(state.speed() / 20.0), notch,
                state.reverser(), doorState, lightMode, entity.pantographTargetRaised(),
                entity.rollsignIndex(), entity.announcementIndex(), wheelRotation,
                body ? entity.doorMovement(VehicleDoor.LEFT, partialTick) : 0,
                body ? entity.doorMovement(VehicleDoor.RIGHT, partialTick) : 0,
                state.formationIndex(), state.formationSize());
        view.setPose(pose);
        view.setPantographMovement(entity.pantographMovement(partialTick));
        view.setControls(entity.rtmInteriorLight(), entity.rtmControlValues());
        return view;
    }
}
