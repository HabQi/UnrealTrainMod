/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.compat.rtm;

import com.unrealtrainmod.vehicle.VehicleDefinition;
import com.unrealtrainmod.vehicle.VehiclePartRole;

/** Shared travel time and control for configured assemblies and scripted pantographs. */
public final class RtmPantograph {
    public static final int STEPS = 40;

    private RtmPantograph() {}

    public static boolean equipped(VehicleDefinition vehicle) {
        return vehicle != null && vehicle.parts().stream()
                .anyMatch(part -> part.role() == VehiclePartRole.BODY && (!part.actions().pantographs().isEmpty()
                        || part.source().scriptOptions().profile().hasPantograph()));
    }
}
