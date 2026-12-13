/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.compat.ir;

import com.unrealtrainmod.train.TrainControlProfile;
import com.unrealtrainmod.vehicle.VehicleRuntimeState;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Logical control, animation and sound definitions contain no client runtime objects. */
public record IrVehicleDefinition(Map<String, IrControlDefinition> controls, Map<String, IrModelControl> modelControls,
                                   List<IrAnimationDefinition> animations, double maxSpeedKmh, TrainControlProfile controlProfile,
                                   IrVehicleSounds sounds, IrLightingDefinition lighting, IrExhaust exhaust) {
    public static final IrVehicleDefinition NONE = new IrVehicleDefinition(Map.of(), Map.of(), List.of(), 200,
            TrainControlProfile.RTM, IrVehicleSounds.NONE, IrLightingDefinition.NONE, IrExhaust.NONE);

    public IrVehicleDefinition {
        controls = Map.copyOf(controls);
        modelControls = Map.copyOf(modelControls);
        animations = List.copyOf(animations);
    }

    public IrVehicleDefinition withMaxSpeedKmh(double speed) {
        return speed == maxSpeedKmh ? this : new IrVehicleDefinition(controls, modelControls, animations, speed, controlProfile, sounds, lighting, exhaust);
    }

    public float value(String group, Map<String, Float> values, VehicleRuntimeState state, boolean front, boolean rear) {
        var control = controls.get(group);
        if (control == null) return 0;
        // A preview has no authoritative driving state and uses the authored defaults.
        if (state == null) return control.defaultValue();
        return control.readOnly() ? control.driver().sample(state, maxSpeedKmh, front, rear)
                : values.getOrDefault(group, control.defaultValue());
    }

    public boolean active(Set<String> groups, IrVehicleSnapshot snapshot, VehicleRuntimeState state) {
        for (String group : groups) {
            if (value(group, snapshot.values(), state, snapshot.frontCoupled(), snapshot.rearCoupled()) >= 0.5f) return true;
        }
        return false;
    }
}
